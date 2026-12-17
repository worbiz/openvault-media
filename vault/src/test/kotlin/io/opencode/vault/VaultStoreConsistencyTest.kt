package io.opencode.vault

import io.opencode.vaultdomain.AppResult
import io.opencode.vaultdomain.MediaMeta
import io.opencode.vaultdomain.VaultEntry
import okio.Buffer
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.Source
import okio.buffer
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression tests for the D-series vault findings:
 *
 *  - D1 lost update: put/delete/updateMeta do a read-modify-write of the index;
 *    without mutual exclusion concurrent operations overwrite each other.
 *  - D2 use-after-zeroize: lock() zeroizes key material that an in-flight
 *    operation still holds, which would persist an unreadable index.
 *  - D3 delete order: the object file used to be removed before the index was
 *    persisted, so a failed index write left a dangling index entry.
 *
 * The tests run against the real file system (FileSystem.SYSTEM) because they
 * need real threads; FakeFileSystem makes no thread-safety guarantees.
 */
class VaultStoreConsistencyTest {

    private fun meta(title: String) = MediaMeta(
        title = title,
        sourceUrl = "https://example.com/v",
        extractor = "example",
        originalFileName = "$title.mp4",
        mimeType = "video/mp4",
        extension = "mp4",
        durationSeconds = 12L,
        sizeBytes = 0L,
        createdAtEpochMs = 1L,
    )

    private fun payload(seed: Int) = "secret-$seed ".repeat(64).toByteArray()

    private fun newStore(root: Path, fs: FileSystem = FileSystem.SYSTEM) =
        FileVaultStore(root = root, fs = fs, crypto = VaultCrypto())

    /**
     * A [Source] that parks inside read() until released, so an operation can be
     * pinned mid-flight. Wrapped with `.buffer()` because okio's BufferedSource
     * is a sealed interface and cannot be implemented outside okio itself.
     */
    private class GatedSource(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
        private val delegate: Source,
    ) : Source by delegate {
        override fun read(sink: Buffer, byteCount: Long): Long {
            entered.countDown()
            if (!release.await(30, TimeUnit.SECONDS)) throw IOException("gated source was never released")
            return delegate.read(sink, byteCount)
        }
    }

    @Test
    fun `concurrent puts do not lose index entries`() {
        val root = Files.createTempDirectory("ov-d1").toString().toPath()
        val store = newStore(root)
        store.initialize("correct horse battery staple".toCharArray()).getOrThrow()

        val errors = ConcurrentLinkedQueue<Throwable>()
        val workers = (1..8).map { t ->
            thread {
                try {
                    repeat(2) { n ->
                        store.put(Buffer().write(payload(t * 10 + n)), meta("t$t-$n")).getOrThrow()
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        workers.forEach { it.join(60_000) }

        assertTrue(errors.isEmpty(), "put failed under concurrency: ${errors.firstOrNull()}")
        // D1: without the lock the last writeIndex() wins and earlier entries are
        // dropped from the index while their .chk files stay behind as orphans.
        assertEquals(16, store.list().getOrThrow().size, "index entries lost under concurrent put()")
    }

    @Test
    fun `lock waits for in-flight put and leaves the index readable`() {
        val root = Files.createTempDirectory("ov-d2").toString().toPath()
        val store = newStore(root)
        // Fresh array per call: the store zeroizes the passphrase it is given (D10).
        val pass = "correct horse battery staple"
        store.initialize(pass.toCharArray()).getOrThrow()

        val enteredRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val source = GatedSource(enteredRead, releaseRead, Buffer().write(payload(1))).buffer()

        var putResult: AppResult<VaultEntry>? = null
        val putWorker = thread { putResult = store.put(source, meta("gated")) }
        assertTrue(enteredRead.await(10, TimeUnit.SECONDS), "put() never reached its source read")

        val lockDone = CountDownLatch(1)
        val lockWorker = thread { store.lock(); lockDone.countDown() }
        // D2: lock() must not return while a put still holds the key material
        // it is about to zeroize.
        assertFalse(
            lockDone.await(500, TimeUnit.MILLISECONDS),
            "lock() completed while a put() was still running - keys would be zeroized mid-operation",
        )

        releaseRead.countDown()
        putWorker.join(60_000)
        lockWorker.join(60_000)

        assertTrue(putResult?.isSuccess == true, "put() failed after racing lock(): $putResult")
        assertFalse(store.isUnlocked, "lock() must still take effect once the put finished")
        // If lock() had zeroized dekMaster/mldsaPrivate mid-put, this index write
        // would be signed with zeroized keys and could never be verified again.
        assertTrue(store.unlock(pass.toCharArray()).isSuccess, "unlock failed - index was corrupted by zeroized keys")
        assertEquals(1, store.list().getOrThrow().size, "entry must survive lock() racing put()")
    }

    @Test
    fun `delete persists the index before removing the object file`() {
        val root = Files.createTempDirectory("ov-d3").toString().toPath()
        val failIndexWrites = AtomicBoolean(false)
        val flaky = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun atomicMove(source: Path, target: Path) {
                if (failIndexWrites.get() && target.name == "index.enc.json") {
                    throw IOException("simulated index write failure")
                }
                super.atomicMove(source, target)
            }
        }
        val store = newStore(root, flaky)
        store.initialize("correct horse battery staple".toCharArray()).getOrThrow()
        val data = payload(3)
        val entry = store.put(Buffer().write(data), meta("victim")).getOrThrow()

        failIndexWrites.set(true)
        val failed = store.delete(entry.id)
        failIndexWrites.set(false)
        assertTrue(failed.isFailure, "delete() must report the index write failure")

        // D3: the index on disk must be untouched, and the object file must
        // still exist. The old order removed the object first, so open() here
        // failed with VAULT_CORRUPT ("Missing vault object").
        assertEquals(1, store.list().getOrThrow().size, "index must still list the entry after the failed delete()")
        val opened = store.open(entry.id).getOrThrow()
        assertEquals(data.toList(), opened.source.readByteArray().toList(), "object file must still be readable")

        // The vault is consistent, so retrying after the transient failure works.
        assertTrue(store.delete(entry.id).isSuccess, "retry after the transient index failure must succeed")
        assertTrue(store.list().getOrThrow().isEmpty(), "entry must be gone after the successful retry")
    }
}

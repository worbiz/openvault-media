package io.opencode.vault

import io.opencode.vaultdomain.MediaMeta
import okio.Buffer
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileVaultStoreTest {
    @Test
    fun `init unlock put open list delete roundtrip`() {
        val fs = FakeFileSystem()
        val root = "/vault".toPath()
        fs.createDirectories(root)
        val store = FileVaultStore(root = root, fs = fs, crypto = VaultCrypto())

        // Fresh array per call: the store zeroizes the passphrase array it is
        // handed (D10), so the same instance must not be reused across calls.
        val pass = "correct horse battery staple"
        assertTrue(store.initialize(pass.toCharArray()).isSuccess)
        store.lock()
        assertTrue(!store.isUnlocked)
        assertTrue(store.unlock(pass.toCharArray()).isSuccess)
        assertTrue(store.isUnlocked)

        val payload = "hello secret media ".repeat(2000).toByteArray()
        val meta = MediaMeta(
            title = "Test Video",
            sourceUrl = "https://example.com/v",
            extractor = "example",
            originalFileName = "test.mp4",
            mimeType = "video/mp4",
            extension = "mp4",
            durationSeconds = 12,
            sizeBytes = payload.size.toLong(),
            createdAtEpochMs = 1L,
        )
        val entry = store.put(Buffer().write(payload), meta).getOrThrow()
        assertEquals("Test Video", entry.meta.title)

        val list = store.list().getOrThrow()
        assertEquals(1, list.size)

        val opened = store.open(entry.id).getOrThrow()
        val out = opened.source.readByteArray()
        assertEquals(payload.toList(), out.toList())

        assertTrue(store.delete(entry.id).isSuccess)
        assertTrue(store.list().getOrThrow().isEmpty())
    }

    @Test
    fun `wrong passphrase fails unlock`() {
        val fs = FakeFileSystem()
        val root = "/vault2".toPath()
        fs.createDirectories(root)
        val store = FileVaultStore(root = root, fs = fs, crypto = VaultCrypto())
        store.initialize("right".toCharArray()).getOrThrow()
        store.lock()
        val res = store.unlock("wrong".toCharArray())
        assertTrue(res.isFailure)
    }
}

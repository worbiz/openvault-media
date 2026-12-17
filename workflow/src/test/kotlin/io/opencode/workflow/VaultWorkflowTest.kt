package io.opencode.workflow

import io.opencode.vaultdomain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okio.BufferedSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-pipeline tests: VaultWorkflow against fakes for all four ports
 * ([VaultStore], [DownloadEngine], [Transcoder], [ExportService]).
 * [Dispatchers.Unconfined] makes every suspend step run inline, so the
 * state flows are asserted synchronously after each call.
 */
class VaultWorkflowTest {

    @Test
    fun `unlock on a fresh vault initializes it, zeroizes the passphrase and lists entries`() = runBlocking<Unit> {
        val vault = FakeVault().apply { items[VaultId("seed-1")] = entry(VaultId("seed-1"), "Seed clip") }
        val workflow = newWorkflow(vault, FakeEngine(unused()))

        val pw = "correct horse".toCharArray()
        val r = workflow.unlock(pw)

        assertTrue(r.isSuccess)
        assertTrue(vault.initialized, "initialize() must be chosen when no vault exists")
        assertFalse(vault.unlockedCall)
        assertTrue(workflow.unlocked.value)
        assertTrue(workflow.vaultExists.value)
        // D10 end-to-end: the store wiped the array the UI handed over.
        assertTrue(pw.all { it == Char(0) }, "passphrase must be zeroized")
        assertEquals("Vault unlocked", workflow.status.value)
        assertEquals(listOf(VaultId("seed-1")), workflow.entries.value.map { it.id })
        assertFalse(workflow.busy.value)
    }

    @Test
    fun `unlock on an existing vault goes through unlock, not initialize`() = runBlocking<Unit> {
        val vault = FakeVault().apply { existing = true }
        val workflow = newWorkflow(vault, FakeEngine(unused()))

        val r = workflow.unlock("pw".toCharArray())

        assertTrue(r.isSuccess)
        assertFalse(vault.initialized)
        assertTrue(vault.unlockedCall)
        assertTrue(workflow.unlocked.value)
        assertFalse(workflow.busy.value)
    }

    @Test
    fun `lock clears the entries and reports the locked state`() = runBlocking<Unit> {
        val vault = FakeVault().apply {
            existing = true
            items[VaultId("seed-1")] = entry(VaultId("seed-1"), "Seed clip")
        }
        val workflow = newWorkflow(vault, FakeEngine(unused()))
        workflow.unlock("pw".toCharArray())
        assertEquals(1, workflow.entries.value.size)

        workflow.lock()

        assertFalse(workflow.unlocked.value)
        assertTrue(workflow.entries.value.isEmpty())
        assertEquals("Locked", workflow.status.value)
    }

    @Test
    fun `download runs engine then vault put, deletes the temp file and surfaces progress`() = runBlocking<Unit> {
        val vault = FakeVault().apply { existing = true; unlockedState = true }
        val temp = File.createTempFile("workflow-dl", ".mp4").apply { writeText("movie-bytes") }
        val artifact = DownloadArtifact(temp.absolutePath, mediaMeta("Clip"))
        val engine = FakeEngine(Result.success(artifact))
        val wf = newWorkflow(vault, engine)
        var busyDuring: Boolean? = null
        var statusDuring: String? = null
        engine.hooks = {
            busyDuring = wf.busy.value
            statusDuring = wf.status.value
        }

        val r = wf.download("https://example.com/watch?v=1")

        assertTrue(r.isSuccess)
        assertEquals("movie-bytes", vault.consumedSource, "plaintext must reach the vault")
        assertFalse(temp.exists(), "temp file must be deleted after put()")
        assertEquals("42.0", statusDuring?.let { s -> Regex("""percent=([\d.]+)""").find(s)?.groupValues?.get(1) })
        assertEquals(true, busyDuring, "workflow must be busy while the engine runs")
        assertEquals("Saved to vault: Clip", wf.status.value)
        assertEquals(1, wf.entries.value.size, "put() result must be refreshed into the list")
        assertFalse(wf.busy.value)
    }

    @Test
    fun `a failed download keeps the engine error and stores nothing`() = runBlocking<Unit> {
        val vault = FakeVault().apply { existing = true; unlockedState = true }
        val engine = FakeEngine(appFailure(ErrorCode.ENGINE_FAILED, "yt-dlp exited with 1"))
        val wf = newWorkflow(vault, engine)

        val r = wf.download("https://example.com/watch?v=1")

        assertTrue(r.isFailure)
        assertEquals("yt-dlp exited with 1", wf.status.value)
        assertNull(vault.consumedSource, "vault.put must not run on a failed download")
        assertTrue(wf.entries.value.isEmpty())
        assertFalse(wf.busy.value)
    }

    @Test
    fun `download fails cleanly when the temp file is already gone`() = runBlocking<Unit> {
        val vault = FakeVault().apply { existing = true; unlockedState = true }
        // No file on disk: File.source() throws, and that must surface as a
        // failure - an exception escaping the coroutine would crash the app.
        val missing = File(System.getProperty("java.io.tmpdir"), "opencode-workflow-missing-${System.nanoTime()}.mp4")
        val engine = FakeEngine(Result.success(DownloadArtifact(missing.absolutePath, mediaMeta("Ghost"))))
        val wf = newWorkflow(vault, engine)

        val r = wf.download("https://example.com/watch?v=1")

        assertTrue(r.isFailure)
        assertEquals("Failed to store object in vault", wf.status.value)
        assertNull(vault.consumedSource, "vault.put must not run")
        assertFalse(wf.busy.value)
    }

    @Test
    fun `export runs through the injected ExportService with the target the UI chose`() = runBlocking<Unit> {
        val vault = FakeVault().apply { existing = true; unlockedState = true }
        val exporter = FakeExport()
        val wf = newWorkflow(vault, FakeEngine(unused()), exporter = exporter)
        val target: ExportTarget = ExportTarget.FilePath("/home/user/Downloads/clip.mp4")

        val r = wf.export(VaultId("seed-1"), target)

        assertTrue(r.isSuccess)
        assertEquals(listOf(VaultId("seed-1") to target), exporter.calls)
        assertEquals("Exported: file:///exported.mp4", wf.status.value)
        assertFalse(wf.busy.value)
    }

    @Test
    fun `transcode stores the converted entry and refreshes the list`() = runBlocking<Unit> {
        val vault = FakeVault().apply {
            existing = true
            unlockedState = true
            items[VaultId("seed-1")] = entry(VaultId("seed-1"), "Seed clip")
        }
        val wf = newWorkflow(vault, FakeEngine(unused()))

        val mp3 = wf.toMp3(VaultId("seed-1"))
        assertTrue(mp3.isSuccess)
        assertEquals("MP3 created", wf.status.value)
        assertEquals(2, wf.entries.value.size)

        val ogg = wf.toOgg(VaultId("seed-1"))
        assertTrue(ogg.isSuccess)
        assertEquals("OGG created", wf.status.value)
        assertEquals(3, wf.entries.value.size)
        assertFalse(wf.busy.value)
    }

    // --- fakes for the four ports -------------------------------------------------

    private fun newWorkflow(
        vault: FakeVault,
        engine: DownloadEngine,
        transcoder: Transcoder = FakeTranscoder(vault),
        exporter: ExportService = FakeExport(),
    ) = VaultWorkflow(vault, engine, transcoder, exporter, Dispatchers.Unconfined)

    private fun unused() = appFailure<DownloadArtifact>(ErrorCode.UNKNOWN, "unused")

    private class FakeVault : VaultStore {
        var existing = false
        var unlockedState = false
        var initialized = false
        var unlockedCall = false
        val items = LinkedHashMap<VaultId, VaultEntry>()
        var consumedSource: String? = null

        override val isUnlocked: Boolean get() = unlockedState

        override fun exists(): Boolean = existing

        override fun initialize(passphrase: CharArray): AppResult<Unit> {
            passphrase.fill(Char(0)) // D10 contract, like FileVaultStore
            initialized = true
            existing = true
            unlockedState = true
            return Result.success(Unit)
        }

        override fun unlock(passphrase: CharArray): AppResult<Unit> {
            passphrase.fill(Char(0)) // D10 contract, like FileVaultStore
            unlockedCall = true
            if (!existing) return appFailure(ErrorCode.VAULT_AUTH_FAILED, "No vault to unlock")
            unlockedState = true
            return Result.success(Unit)
        }

        override fun lock() {
            unlockedState = false
        }

        override fun put(source: BufferedSource, meta: MediaMeta, derivedFrom: VaultId?): AppResult<VaultEntry> {
            if (!unlockedState) return appFailure(ErrorCode.VAULT_LOCKED, "Vault is locked")
            consumedSource = source.readUtf8()
            val new = entry(VaultId("e${items.size + 1}"), meta.title, storedAt = items.size + 1L)
            items[new.id] = new
            return Result.success(new)
        }

        override fun open(id: VaultId): AppResult<DecryptedObject> =
            appFailure(ErrorCode.UNKNOWN, "open() is not part of these workflow tests")

        override fun list(): AppResult<List<VaultEntry>> =
            Result.success(items.values.sortedByDescending { it.storedAtEpochMs })

        override fun delete(id: VaultId): AppResult<Unit> {
            items.remove(id)
            return Result.success(Unit)
        }
    }

    private class FakeEngine(private val result: AppResult<DownloadArtifact>) : DownloadEngine {
        /** Invoked while the download runs - lets a test observe busy/status mid-flight. */
        var hooks: (() -> Unit)? = null

        override fun download(job: DownloadJob, onProgress: (JobState) -> Unit): AppResult<DownloadArtifact> {
            onProgress(JobState.Running(job.id, 42.0, null))
            hooks?.invoke()
            return result
        }
    }

    private class FakeTranscoder(private val vault: FakeVault) : Transcoder {
        override fun toMp3(sourceId: VaultId, bitRateKbps: Int, sampleRateHz: Int): AppResult<VaultEntry> =
            convert(sourceId, "mp3")

        override fun toOgg(sourceId: VaultId, bitRateKbps: Int, sampleRateHz: Int): AppResult<VaultEntry> =
            convert(sourceId, "ogg")

        private fun convert(sourceId: VaultId, ext: String): AppResult<VaultEntry> {
            val src = vault.items[sourceId]
                ?: return appFailure(ErrorCode.INVALID_ARGUMENT, "Entry not found: $sourceId")
            val out = VaultEntry(
                id = VaultId("${sourceId.value}.$ext"),
                meta = src.meta.copy(extension = ext),
                storedAtEpochMs = src.storedAtEpochMs + 1,
                encryptedSizeBytes = src.encryptedSizeBytes,
                sha256Hex = src.sha256Hex,
                kind = MediaKind.AUDIO,
            )
            vault.items[out.id] = out
            return Result.success(out)
        }
    }

    private class FakeExport : ExportService {
        val calls = mutableListOf<Pair<VaultId, ExportTarget>>()

        override fun export(id: VaultId, target: ExportTarget): AppResult<ExportResult> {
            calls += id to target
            return Result.success(ExportResult("file:///exported.mp4", 7L))
        }
    }
}

// File-level so the nested fakes above can use them too (a nested class cannot
// reach instance members of the enclosing test class).

private fun mediaMeta(title: String) = MediaMeta(
    title = title,
    mimeType = "video/mp4",
    extension = "mp4",
    createdAtEpochMs = 1L,
)

private fun entry(id: VaultId, title: String, storedAt: Long = 1L) = VaultEntry(
    id = id,
    meta = mediaMeta(title),
    storedAtEpochMs = storedAt,
    encryptedSizeBytes = 42L,
    sha256Hex = "ab",
    kind = MediaKind.VIDEO,
)

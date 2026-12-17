package io.opencode.workflow

import io.opencode.vaultdomain.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source
import java.io.File

/**
 * The vault workflow: the one orchestration seam both Compose apps consume.
 *
 * It owns the observable state - [entries], [status], [busy], plus [unlocked]
 * and [vaultExists] for the vault controls - and drives the four ports
 * ([VaultStore], [DownloadEngine], [Transcoder], [ExportService]) through
 * suspend functions. The UIs supply the coroutine scope and the concrete
 * adapters (and, for export, the destination paths); job creation, temp-file
 * cleanup, list refresh and status text live here so desktop and Android
 * cannot drift apart.
 *
 * Blocking port calls run on [io]; progress callbacks only update [status],
 * a thread-safe [MutableStateFlow].
 */
class VaultWorkflow(
    private val vault: VaultStore,
    private val engine: DownloadEngine,
    private val transcoder: Transcoder,
    private val exporter: ExportService,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _entries = MutableStateFlow<List<VaultEntry>>(emptyList())
    val entries: StateFlow<List<VaultEntry>> = _entries.asStateFlow()

    private val _status = MutableStateFlow("Vault locked. Set passphrase to init/unlock.")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _unlocked = MutableStateFlow(vault.isUnlocked)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    private val _vaultExists = MutableStateFlow(vault.exists())
    val vaultExists: StateFlow<Boolean> = _vaultExists.asStateFlow()

    /**
     * Initializes a fresh vault or unlocks an existing one - [passphrase] is
     * zeroized by the store (D10) and must be a fresh array per call. On
     * success the list is refreshed so the UI sees the entries immediately.
     */
    suspend fun unlock(passphrase: CharArray): AppResult<Unit> = running {
        val r = withContext(io) {
            if (vault.exists()) vault.unlock(passphrase) else vault.initialize(passphrase)
        }
        _vaultExists.value = vault.exists()
        _unlocked.value = vault.isUnlocked
        _status.value = r.fold({ "Vault unlocked" }, { it.message ?: "Vault error" })
        if (r.isSuccess) refresh()
        r
    }

    suspend fun lock() {
        withContext(io) { vault.lock() }
        _unlocked.value = false
        _entries.value = emptyList()
        _status.value = "Locked"
    }

    suspend fun refresh() {
        _entries.value = withContext(io) { vault.list().getOrElse { emptyList() } }
    }

    /**
     * Downloads [url] via the engine, stores the artifact in the vault and
     * deletes the temp file. Progress surfaces as [status]; the result carries
     * the final message (or the engine/vault error).
     */
    suspend fun download(url: String): AppResult<String> = running("Downloading (480-1280p mp4)…") {
        val job = DownloadJob(JobId(System.currentTimeMillis().toString()), url.trim(), requestedAtEpochMs = System.currentTimeMillis())
        val res = withContext(io) { engine.download(job) { st -> _status.value = st.toString() } }
        val out: AppResult<String> = res.fold(
            { art ->
                val put = withContext(io) {
                    // File.source() throws when the temp file vanished (cleared
                    // by the OS, prior failure): map that to a failure instead
                    // of letting it escape the coroutine and crash the app.
                    appResultOf(ErrorCode.IO_ERROR, "Failed to store object in vault") {
                        try {
                            File(art.tempFilePath).source().buffer().use { src -> vault.put(src, art.meta) }
                        } finally {
                            // The download temp file is ours on every path,
                            // success and failure alike.
                            File(art.tempFilePath).delete()
                        }
                    }.fold({ it }, { Result.failure(it) })
                }
                put.map { "Saved to vault: ${art.meta.title}" }
            },
            { Result.failure(it) },
        )
        refresh()
        _status.value = out.fold({ it }, { e -> e.message ?: "Failed" })
        out
    }

    suspend fun toMp3(id: VaultId): AppResult<VaultEntry> = transcode("MP3 created", id) { transcoder.toMp3(it) }

    suspend fun toOgg(id: VaultId): AppResult<VaultEntry> = transcode("OGG created", id) { transcoder.toOgg(it) }

    /** Export goes through the injected [ExportService]; the UI picks the target. */
    suspend fun export(id: VaultId, target: ExportTarget): AppResult<ExportResult> = running {
        val r = withContext(io) { exporter.export(id, target) }
        _status.value = r.fold({ "Exported: ${it.location}" }, { it.message ?: "Export failed" })
        r
    }

    private suspend fun transcode(okStatus: String, id: VaultId, op: (VaultId) -> AppResult<VaultEntry>): AppResult<VaultEntry> = running {
        val r = withContext(io) { op(id) }
        refresh()
        _status.value = r.fold({ okStatus }, { it.message ?: "Transcode failed" })
        r
    }

    /** Marks the workflow busy for the duration of [block] and publishes [startStatus] first. */
    private suspend fun <T> running(startStatus: String? = null, block: suspend () -> T): T {
        _busy.value = true
        if (startStatus != null) _status.value = startStatus
        try {
            return block()
        } finally {
            _busy.value = false
        }
    }
}

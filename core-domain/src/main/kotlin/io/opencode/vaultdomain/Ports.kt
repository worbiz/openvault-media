package io.opencode.vaultdomain

import okio.BufferedSource

interface DownloadEngine {
    fun probe(url: String): AppResult<MediaInfo>
    fun download(job: DownloadJob, onProgress: (JobState) -> Unit): AppResult<DownloadArtifact>
    fun cancel(jobId: JobId): Boolean
    fun supportedSitesNotice(): String
}

data class DownloadArtifact(
    val tempFilePath: String,
    val meta: MediaMeta,
)

/**
 * Encrypted media vault.
 *
 * Passphrase contract (D10): [initialize] and [unlock] zeroize the [CharArray]
 * they are handed before returning - on the success path and on every failure
 * path alike. Callers must therefore pass a fresh array per call and must not
 * reuse it afterwards: the second call would receive an already wiped passphrase.
 */
interface VaultStore {
    val isUnlocked: Boolean
    fun exists(): Boolean

    /** Creates a new vault. Zeroizes [passphrase] before returning. */
    fun initialize(passphrase: CharArray): AppResult<Unit>

    /** Unlocks an existing vault. Zeroizes [passphrase] before returning. */
    fun unlock(passphrase: CharArray): AppResult<Unit>
    fun lock()
    fun put(source: BufferedSource, meta: MediaMeta, derivedFrom: VaultId? = null): AppResult<VaultEntry>
    fun open(id: VaultId): AppResult<DecryptedObject>
    fun list(): AppResult<List<VaultEntry>>
    fun readMeta(id: VaultId): AppResult<VaultEntry>
    fun delete(id: VaultId): AppResult<Unit>
    fun updateMeta(id: VaultId, meta: MediaMeta): AppResult<VaultEntry>
}

data class DecryptedObject(
    val entry: VaultEntry,
    val source: BufferedSource,
)

interface Transcoder {
    fun toMp3(sourceId: VaultId, bitRateKbps: Int = 320, sampleRateHz: Int = 44100): AppResult<VaultEntry>
    fun toOgg(sourceId: VaultId, bitRateKbps: Int = 320, sampleRateHz: Int = 44100): AppResult<VaultEntry>
}

interface MetadataService {
    fun read(id: VaultId): AppResult<Map<String, String>>
    fun write(id: VaultId, patch: Map<String, String?>): AppResult<VaultEntry>
    fun strip(id: VaultId, keepKeys: Set<String> = emptySet()): AppResult<VaultEntry>
}

interface ExportService {
    fun export(id: VaultId, target: ExportTarget): AppResult<ExportResult>
}

sealed interface ExportTarget {
    data class FilePath(val absolutePath: String) : ExportTarget
    data class AndroidMedia(val collection: AndroidCollection, val displayName: String) : ExportTarget
}

enum class AndroidCollection { DOWNLOADS, MUSIC }

data class ExportResult(val location: String, val bytes: Long)

typealias AppResult<T> = Result<T>

fun <T> appFailure(code: ErrorCode, message: String, detail: String? = null, cause: Throwable? = null): AppResult<T> =
    Result.failure(AppException(AppError(code, message, detail, cause?.let { it::class.qualifiedName ?: it::class.simpleName }), cause))

/**
 * Runs [block] and maps whatever it throws to an [AppResult]: an [AppException]
 * keeps its original [AppError], any other failure becomes [appFailure] with
 * [code] and [message]. Inline so call sites can keep their non-local
 * `return appFailure(...)` exits.
 */
inline fun <T> appResultOf(code: ErrorCode, message: String, block: () -> T): AppResult<T> =
    runCatching(block).fold(
        onSuccess = { Result.success(it) },
        onFailure = {
            when (it) {
                is AppException -> Result.failure(it)
                else -> appFailure(code, message, cause = it)
            }
        },
    )

class AppException(val error: AppError, cause: Throwable? = null) : RuntimeException(error.message, cause)

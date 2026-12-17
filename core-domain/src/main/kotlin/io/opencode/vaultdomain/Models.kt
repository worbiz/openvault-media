package io.opencode.vaultdomain

import kotlinx.serialization.Serializable

@JvmInline
@Serializable
value class VaultId(val value: String) {
    override fun toString(): String = value
}

@JvmInline
@Serializable
value class JobId(val value: String) {
    override fun toString(): String = value
}

@Serializable
data class FormatPolicy(
    val container: Container = Container.MP4,
    val minHeight: Int = 480,
    val maxHeight: Int = 1280,
) {
    init {
        require(minHeight in 144..4320) { "minHeight out of range: $minHeight" }
        require(maxHeight in minHeight..4320) { "maxHeight out of range: $maxHeight" }
    }
}

@Serializable
enum class Container { MP4, WEBM, MKV }

@Serializable
data class DownloadJob(
    val id: JobId,
    val url: String,
    val format: FormatPolicy = FormatPolicy(),
    val requestedAtEpochMs: Long,
)

@Serializable
data class MediaMeta(
    val title: String,
    val sourceUrl: String? = null,
    val extractor: String? = null,
    val originalFileName: String? = null,
    val mimeType: String,
    val extension: String,
    val durationSeconds: Long? = null,
    val sizeBytes: Long? = null,
    val createdAtEpochMs: Long,
    val tags: Map<String, String> = emptyMap(),
)

@Serializable
data class VaultEntry(
    val id: VaultId,
    val meta: MediaMeta,
    val storedAtEpochMs: Long,
    val encryptedSizeBytes: Long,
    val sha256Hex: String,
    val derivedFrom: VaultId? = null,
    val kind: MediaKind,
)

@Serializable
enum class MediaKind { VIDEO, AUDIO, OTHER }

sealed interface JobState {
    data object Queued : JobState
    data class Probing(val jobId: JobId) : JobState
    data class Running(val jobId: JobId, val percent: Double?, val message: String? = null) : JobState
    data class PostProcessing(val jobId: JobId, val message: String? = null) : JobState
    data class Done(val jobId: JobId, val entryId: VaultId) : JobState
    data class Cancelled(val jobId: JobId) : JobState
    data class Failed(val jobId: JobId, val error: AppError) : JobState
}

@Serializable
data class AppError(
    val code: ErrorCode,
    val message: String,
    val detail: String? = null,
    val causeType: String? = null,
)

@Serializable
enum class ErrorCode {
    NETWORK,
    UNSUPPORTED_URL,
    FORMAT_UNAVAILABLE,
    ENGINE_NOT_FOUND,
    ENGINE_FAILED,
    VAULT_LOCKED,
    VAULT_CORRUPT,
    VAULT_AUTH_FAILED,
    CRYPTO_ERROR,
    IO_ERROR,
    TRANSCODE_FAILED,
    METADATA_FAILED,
    EXPORT_FAILED,
    CANCELLED,
    INVALID_ARGUMENT,
    UNKNOWN,
}

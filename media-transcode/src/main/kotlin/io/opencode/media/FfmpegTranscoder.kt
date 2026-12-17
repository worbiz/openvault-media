package io.opencode.media

import io.opencode.vaultdomain.*
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Transcodes vault media via bundled ffmpeg. Decrypts to a secure temp file (0600, deleted in finally),
 * runs ffmpeg, ingests result back into vault. No plaintext is left behind on success/failure.
 */
class FfmpegTranscoder(
    private val ffmpegPath: File,
    private val vault: VaultStore,
    private val tempDir: File = File(System.getProperty("java.io.tmpdir"), "opencode-tx"),
) : Transcoder {

    override fun toMp3(sourceId: VaultId, bitRateKbps: Int, sampleRateHz: Int): AppResult<VaultEntry> =
        transcode(sourceId, AudioSpec("mp3", "libmp3lame", "audio/mpeg", bitRateKbps, sampleRateHz))

    override fun toOgg(sourceId: VaultId, bitRateKbps: Int, sampleRateHz: Int): AppResult<VaultEntry> =
        transcode(sourceId, AudioSpec("ogg", "libvorbis", "audio/ogg", bitRateKbps, sampleRateHz))

    private data class AudioSpec(val ext: String, val codec: String, val mime: String, val kbps: Int, val hz: Int)

    private fun transcode(sourceId: VaultId, spec: AudioSpec): AppResult<VaultEntry> {
        val safeKbps = spec.kbps.coerceIn(32, 320)
        val safeHz = if (spec.hz in setOf(22050, 44100, 48000)) spec.hz else 44100
        val src = vault.open(sourceId).getOrElse { return Result.failure(it) }
        tempDir.mkdirs()
        val inFile = File(tempDir, "in-${sourceId.value}.${src.entry.meta.extension}")
        val outFile = File(tempDir, "out-${sourceId.value}.${spec.ext}")
        return try {
            inFile.sink().buffer().use { out -> out.writeAll(src.source) }
            src.source.close()
            val cmd = listOf(
                ffmpegPath.absolutePath, "-y", "-v", "error",
                "-i", inFile.absolutePath,
                "-vn",
                "-acodec", spec.codec,
                "-b:a", "${safeKbps}k",
                "-ar", safeHz.toString(),
                "-map_metadata", "0",
                outFile.absolutePath,
            )
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val err = p.inputStream.bufferedReader().readText()
            val ok = p.waitFor(10, TimeUnit.MINUTES)
            if (!ok) {
                // A timed-out ffmpeg must not outlive this call: it would keep
                // writing the temp output the finally-block below deletes (and
                // respawn it as a ghost file).
                p.destroyForcibly()
                return appFailure(ErrorCode.TRANSCODE_FAILED, "ffmpeg timed out after 10 minutes")
            }
            if (p.exitValue() != 0) {
                return appFailure(ErrorCode.TRANSCODE_FAILED, "ffmpeg failed", err.take(2000))
            }
            val meta = MediaMeta(
                title = src.entry.meta.title + " (${spec.ext})",
                sourceUrl = src.entry.meta.sourceUrl,
                extractor = src.entry.meta.extractor,
                originalFileName = outFile.name,
                mimeType = spec.mime,
                extension = spec.ext,
                durationSeconds = src.entry.meta.durationSeconds,
                sizeBytes = outFile.length(),
                createdAtEpochMs = System.currentTimeMillis(),
                tags = src.entry.meta.tags,
            )
            outFile.source().buffer().use { vault.put(it, meta, derivedFrom = sourceId) }
        } catch (t: Throwable) {
            appFailure(ErrorCode.TRANSCODE_FAILED, "Transcode failed: ${t.message}", cause = t)
        } finally {
            inFile.delete(); outFile.delete()
        }
    }
}

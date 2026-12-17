package io.opencode.engine

import io.opencode.vaultdomain.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Engine A adapter: controls a bundled yt-dlp binary (full site support) via process/JSON.
 * Requires bundled: yt-dlp (standalone/pyz+python), ffmpeg/ffprobe, (optional) js-runtime.
 */
class YtDlpEngineAdapter(
    private val ytDlpPath: File,
    private val ffmpegDir: File? = null,
    private val jsRuntimePath: File? = null,
    private val workDir: File = File(System.getProperty("java.io.tmpdir"), "opencode-dl"),
) : DownloadEngine {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val procs = java.util.concurrent.ConcurrentHashMap<JobId, Process>()

    override fun supportedSitesNotice(): String = "Uses bundled yt-dlp engine (all yt-dlp supported sites)."

    override fun probe(url: String): AppResult<MediaInfo> = runCatching {
        requireUrl(url)
        val cmd = mutableListOf(ytDlpPath.absolutePath, "--dump-single-json", "--no-playlist", "--no-warnings")
        ffmpegArgs(cmd)
        jsArgs(cmd)
        cmd += url
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor(120, TimeUnit.SECONDS)
        if (!code || p.exitValue() != 0) {
            return appFailure(ErrorCode.ENGINE_FAILED, "yt-dlp probe failed", out.take(2000))
        }
        val info = json.decodeFromString<YtDlpInfo>(out.lineSequence().last { it.trim().startsWith("{") })
        MediaInfo(
            url = url,
            title = info.title ?: info.id ?: url,
            extractor = info.extractor ?: info.extractorKey ?: "unknown",
            durationSeconds = info.duration?.toLong(),
            thumbnailUrl = info.thumbnail,
            availableHeights = info.formats?.mapNotNull { it.height }?.distinct()?.sorted() ?: emptyList(),
        )
    }.fold(onSuccess = { Result.success(it) }, onFailure = { mapErr(it) })

    override fun download(job: DownloadJob, onProgress: (JobState) -> Unit): AppResult<DownloadArtifact> = runCatching {
        requireUrl(job.url)
        workDir.mkdirs()
        val outTpl = File(workDir, "${job.id.value}.%(ext)s").absolutePath
        val cmd = mutableListOf(
            ytDlpPath.absolutePath,
            "--newline",
            "--no-playlist",
            "--no-color",
            "--restrict-filenames",
            // 480-1280p, prefer mp4
            "-f", "bv*[height<=${job.format.maxHeight}][height>=${job.format.minHeight}][ext=mp4]+ba[ext=m4a]/b[height<=${job.format.maxHeight}][height>=${job.format.minHeight}][ext=mp4]/bv*[height<=${job.format.maxHeight}]+ba/b[height<=${job.format.maxHeight}]/b",
            "--merge-output-format", "mp4",
            "--print", "after_move:filepath",
            "-o", outTpl,
        )
        ffmpegArgs(cmd)
        jsArgs(cmd)
        cmd += job.url

        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        val p = pb.start()
        procs[job.id] = p
        var finalPath: String? = null
        BufferedReader(InputStreamReader(p.inputStream)).useLines { lines ->
            lines.forEach { line ->
                val pct = parsePercent(line)
                if (pct != null) onProgress(JobState.Running(job.id, pct, line.take(200)))
                if (line.startsWith("/") || line.matches(Regex("^[A-Za-z]:\\\\.*"))) {
                    // print after_move:filepath gives final path
                    if (File(line.trim()).exists()) finalPath = line.trim()
                }
            }
        }
        val finished = p.waitFor(30, TimeUnit.MINUTES)
        procs.remove(job.id)
        if (!finished) { p.destroyForcibly(); return appFailure(ErrorCode.ENGINE_FAILED, "Download timed out") }
        if (p.exitValue() != 0) return appFailure(ErrorCode.ENGINE_FAILED, "yt-dlp exited with ${p.exitValue()}")

        val path = finalPath?.let { File(it) } ?: findOutputFile(job.id.value)
            ?: return appFailure(ErrorCode.ENGINE_FAILED, "Download finished but output file not found")
        val mime = when (path.extension.lowercase()) {
            "mp4" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
            "mp3" -> "audio/mpeg"; "ogg", "opus" -> "audio/ogg"; "m4a" -> "audio/mp4"
            else -> "application/octet-stream"
        }
        val meta = MediaMeta(
            title = path.nameWithoutExtension,
            sourceUrl = job.url,
            extractor = null,
            originalFileName = path.name,
            mimeType = mime,
            extension = path.extension.lowercase(),
            durationSeconds = null,
            sizeBytes = path.length(),
            createdAtEpochMs = Instant.now().toEpochMilli(),
        )
        DownloadArtifact(tempFilePath = path.absolutePath, meta = meta)
    }.fold(onSuccess = { Result.success(it) }, onFailure = { mapErr(it) })

    override fun cancel(jobId: JobId): Boolean {
        val p = procs.remove(jobId) ?: return false
        p.destroy()
        return true
    }

    private fun ffmpegArgs(cmd: MutableList<String>) {
        ffmpegDir?.let { cmd += listOf("--ffmpeg-location", it.absolutePath) }
    }
    private fun jsArgs(cmd: MutableList<String>) {
        jsRuntimePath?.let { cmd += listOf("--js-runtimes", "node:${it.absolutePath}") }
    }
    private fun requireUrl(url: String) {
        val u = url.trim()
        require(u.startsWith("http://") || u.startsWith("https://")) { "Only http/https URLs are allowed" }
    }
    private fun parsePercent(line: String): Double? {
        val m = Regex("""(\d+(?:\.\d+)?)%""").find(line) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }
    private fun findOutputFile(id: String): File? = workDir.listFiles()?.firstOrNull { it.name.startsWith(id) && it.isFile }
    private fun <T> mapErr(t: Throwable): AppResult<T> = when (t) {
        is IllegalArgumentException -> appFailure(ErrorCode.INVALID_ARGUMENT, t.message ?: "Invalid argument", cause = t)
        else -> appFailure(ErrorCode.ENGINE_FAILED, t.message ?: "Engine error", cause = t)
    }
}

@Serializable
private data class YtDlpInfo(
    val id: String? = null,
    val title: String? = null,
    val extractor: String? = null,
    @SerialName("extractor_key") val extractorKey: String? = null,
    val duration: Double? = null,
    val thumbnail: String? = null,
    val formats: List<YtDlpFormat>? = null,
)

@Serializable
private data class YtDlpFormat(
    val format_id: String? = null,
    val ext: String? = null,
    val height: Int? = null,
    val width: Int? = null,
    val vcodec: String? = null,
    val acodec: String? = null,
)

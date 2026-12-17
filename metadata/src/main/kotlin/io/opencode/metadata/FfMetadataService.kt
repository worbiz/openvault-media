package io.opencode.metadata

import io.opencode.vaultdomain.*
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Metadata read/edit/strip via bundled ffprobe/ffmpeg.
 * Works on a decrypted temp copy, then re-ingests as a new vault version (atomic replace by caller policy).
 */
class FfMetadataService(
    private val ffprobePath: File,
    private val ffmpegPath: File,
    private val vault: VaultStore,
    private val tempDir: File = File(System.getProperty("java.io.tmpdir"), "opencode-meta"),
) : MetadataService {

    override fun read(id: VaultId): AppResult<Map<String, String>> = appResultOf(ErrorCode.METADATA_FAILED, "Metadata read failed") {
        val src = vault.open(id).getOrElse { return Result.failure(it) }
        tempDir.mkdirs()
        val tmp = File(tempDir, "meta-${id.value}.${src.entry.meta.extension}")
        try {
            tmp.sink().buffer().use { it.writeAll(src.source) }
            src.source.close()
            val cmd = listOf(ffprobePath.absolutePath, "-v", "error", "-show_format", "-show_streams", "-of", "default=noprint_wrappers=1", tmp.absolutePath)
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(60, TimeUnit.SECONDS)
            if (p.exitValue() != 0) return appFailure(ErrorCode.METADATA_FAILED, "ffprobe failed", out.take(2000))
            out.lineSequence()
                .mapNotNull { line -> val idx = line.indexOf('='); if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim() }
                .filter { (k, v) -> k.startsWith("TAG:") || k == "duration" || k == "bit_rate" || k == "format_name" }
                .associate { (k, v) -> k.removePrefix("TAG:") to v }
        } finally { tmp.delete() }
    }

    override fun write(id: VaultId, patch: Map<String, String?>): AppResult<VaultEntry> = runCatching {
        val src = vault.open(id).getOrElse { return Result.failure(it) }
        tempDir.mkdirs()
        val inFile = File(tempDir, "meta-in-${id.value}.${src.entry.meta.extension}")
        val outFile = File(tempDir, "meta-out-${id.value}.${src.entry.meta.extension}")
        try {
            inFile.sink().buffer().use { it.writeAll(src.source) }
            src.source.close()
            val cmd = mutableListOf(ffmpegPath.absolutePath, "-y", "-v", "error", "-i", inFile.absolutePath, "-map_metadata", "0", "-codec", "copy")
            for ((k, v) in patch) {
                val key = sanitizeKey(k) ?: continue
                cmd += listOf("-metadata", "$key=${v ?: ""}")
            }
            cmd += outFile.absolutePath
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val err = p.inputStream.bufferedReader().readText()
            p.waitFor(5, TimeUnit.MINUTES)
            if (p.exitValue() != 0) return appFailure(ErrorCode.METADATA_FAILED, "ffmpeg metadata write failed", err.take(2000))
            val newMeta = src.entry.meta.copy(sizeBytes = outFile.length(), tags = src.entry.meta.tags + patch.filterValues { it != null }.mapValues { it.value!! })
            outFile.source().buffer().use { vault.put(it, newMeta, derivedFrom = id) }
        } finally { inFile.delete(); outFile.delete() }
    }.fold(onSuccess = { it.fold({ r -> Result.success(r) }, { e -> Result.failure(e) }) }, onFailure = { appFailure(ErrorCode.METADATA_FAILED, "Metadata write failed", cause = it) })

    override fun strip(id: VaultId, keepKeys: Set<String>): AppResult<VaultEntry> = runCatching {
        val src = vault.open(id).getOrElse { return Result.failure(it) }
        tempDir.mkdirs()
        val inFile = File(tempDir, "strip-in-${id.value}.${src.entry.meta.extension}")
        val outFile = File(tempDir, "strip-out-${id.value}.${src.entry.meta.extension}")
        try {
            inFile.sink().buffer().use { it.writeAll(src.source) }
            src.source.close()
            // -map_metadata -1 strips all; then re-add kept keys if any
            val cmd = mutableListOf(ffmpegPath.absolutePath, "-y", "-v", "error", "-i", inFile.absolutePath, "-map_metadata", "-1", "-codec", "copy")
            for (k in keepKeys) { val key = sanitizeKey(k) ?: continue; val v = src.entry.meta.tags[key] ?: continue; cmd += listOf("-metadata", "$key=$v") }
            cmd += outFile.absolutePath
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val err = p.inputStream.bufferedReader().readText()
            p.waitFor(5, TimeUnit.MINUTES)
            if (p.exitValue() != 0) return appFailure(ErrorCode.METADATA_FAILED, "ffmpeg metadata strip failed", err.take(2000))
            val kept = src.entry.meta.tags.filterKeys { it in keepKeys }
            val newMeta = src.entry.meta.copy(sizeBytes = outFile.length(), tags = kept)
            outFile.source().buffer().use { vault.put(it, newMeta, derivedFrom = id) }
        } finally { inFile.delete(); outFile.delete() }
    }.fold(onSuccess = { it.fold({ r -> Result.success(r) }, { e -> Result.failure(e) }) }, onFailure = { appFailure(ErrorCode.METADATA_FAILED, "Metadata strip failed", cause = it) })

    private fun sanitizeKey(k: String): String? {
        val t = k.trim()
        if (t.isEmpty() || t.length > 64) return null
        return if (Regex("^[A-Za-z0-9_.:-]+$").matches(t)) t else null
    }
}

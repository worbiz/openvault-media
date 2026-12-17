package io.opencode.export

import io.opencode.vaultdomain.*
import okio.buffer
import okio.sink
import java.io.File

class DesktopExportService(private val vault: VaultStore) : ExportService {
    override fun export(id: VaultId, target: ExportTarget): AppResult<ExportResult> = appResultOf(ErrorCode.EXPORT_FAILED, "Export failed") {
        val t = target as? ExportTarget.FilePath
            ?: return appFailure(ErrorCode.INVALID_ARGUMENT, "Desktop export requires FilePath target")
        val obj = vault.open(id).getOrElse { return Result.failure(it) }
        val out = File(t.absolutePath)
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, out.name + ".tmp")
        try {
            tmp.sink().buffer().use { sink -> sink.writeAll(obj.source) }
            obj.source.close()
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) {
                // fallback copy
                tmp.inputStream().use { ins -> out.outputStream().use { os -> ins.copyTo(os) } }
                tmp.delete()
            }
            ExportResult(location = out.absolutePath, bytes = out.length())
        } catch (e: Throwable) {
            tmp.delete(); throw e
        }
    }
}

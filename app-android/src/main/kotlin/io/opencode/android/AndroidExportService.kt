package io.opencode.android

import android.content.ContentResolver
import android.content.ContentValues
import android.provider.MediaStore
import io.opencode.vaultdomain.*
import okio.buffer
import okio.sink

/**
 * Android adapter behind the [ExportService] port: writes an exported object
 * into MediaStore (Downloads/Music). DesktopExportService is the file-path
 * sibling; the two adapters make the port a real seam.
 */
class AndroidExportService(
    private val vault: VaultStore,
    private val resolver: ContentResolver,
) : ExportService {

    override fun export(id: VaultId, target: ExportTarget): AppResult<ExportResult> {
        val t = target as? ExportTarget.AndroidMedia
            ?: return appFailure(ErrorCode.INVALID_ARGUMENT, "Android export requires AndroidMedia target")
        return appResultOf(ErrorCode.EXPORT_FAILED, "Export failed") {
            val obj = vault.open(id).getOrElse { return Result.failure(it) }
            val mime = obj.entry.meta.mimeType
            val uriBase = when (t.collection) {
                AndroidCollection.MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                AndroidCollection.DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, t.displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                val rel = if (t.collection == AndroidCollection.MUSIC) "Music/OpenVault" else "Download/OpenVault"
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            }
            val uri = resolver.insert(uriBase, values) ?: error("MediaStore insert failed")
            resolver.openOutputStream(uri)?.use { os ->
                os.sink().buffer().use { sink -> sink.writeAll(obj.source) }
            } ?: error("Cannot open output stream")
            obj.source.close()
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            ExportResult(uri.toString(), obj.entry.encryptedSizeBytes)
        }
    }
}

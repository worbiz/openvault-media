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
            try {
                val mime = obj.entry.meta.mimeType
                val uriBase = when (t.collection) {
                    AndroidCollection.MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    AndroidCollection.DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
                }
                // Display names come from site-controlled video titles and may
                // contain '/' (e.g. "Song/Remix"), which MediaStore rejects or
                // misplaces - reduce them to plain file-name characters.
                val displayName = t.displayName
                    .filter { it.isLetterOrDigit() || it in " .-_" }
                    .ifEmpty { "export" }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                    val rel = if (t.collection == AndroidCollection.MUSIC) "Music/OpenVault" else "Download/OpenVault"
                    put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                }
                val uri = resolver.insert(uriBase, values) ?: error("MediaStore insert failed")
                try {
                    val written = resolver.openOutputStream(uri)?.use { os ->
                        os.sink().buffer().use { sink -> sink.writeAll(obj.source) }
                    } ?: error("Cannot open output stream")
                    values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    // Report the plaintext bytes actually written - the desktop
                    // adapter does the same; the encrypted size was misleading.
                    ExportResult(uri.toString(), written)
                } catch (e: Throwable) {
                    // Never leave a half-written IS_PENDING row behind: it is
                    // invisible to the user but keeps occupying storage.
                    try { resolver.delete(uri, null, null) } catch (_: Exception) { /* best effort */ }
                    throw e
                }
            } finally {
                // Close the decrypted source on every path; on failure it would
                // otherwise stay reachable and keep the plaintext buffer alive.
                obj.source.close()
            }
        }
    }
}

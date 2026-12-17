package io.opencode.android

import android.content.ContentValues
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.opencode.engine.YtDlpEngineAdapter
import io.opencode.media.FfmpegTranscoder
import io.opencode.vault.FileVaultStore
import io.opencode.vaultdomain.*
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.sink
import okio.source
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val vaultDir = File(filesDir, "vault").toOkioPath()
        val vault = FileVaultStore(vaultDir)
        val engine = YtDlpEngineAdapter(
            ytDlpPath = File(applicationInfo.nativeLibraryDir, "libytdlp.so"),
            ffmpegDir = File(applicationInfo.nativeLibraryDir),
        )
        val transcoder = FfmpegTranscoder(File(applicationInfo.nativeLibraryDir, "libffmpeg.so"), vault)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    AndroidApp(vault, engine, transcoder) { id, collection, name ->
                        exportToMediaStore(id, vault, collection, name)
                    }
                }
            }
        }
    }

    private fun exportToMediaStore(id: VaultId, vault: FileVaultStore, collection: AndroidCollection, displayName: String): AppResult<ExportResult> = runCatching {
        val obj = vault.open(id).getOrElse { return Result.failure(it) }
        val (uriBase, mime) = when (collection) {
            AndroidCollection.MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to obj.entry.meta.mimeType
            AndroidCollection.DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to obj.entry.meta.mimeType
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            val rel = if (collection == AndroidCollection.MUSIC) "Music/OpenVault" else "Download/OpenVault"
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
        }
        val resolver = contentResolver
        val uri = resolver.insert(uriBase, values) ?: error("MediaStore insert failed")
        resolver.openOutputStream(uri)?.use { os ->
            os.sink().buffer().use { sink -> sink.writeAll(obj.source) }
        } ?: error("Cannot open output stream")
        obj.source.close()
        values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        ExportResult(uri.toString(), obj.entry.encryptedSizeBytes)
    }.fold(onSuccess = { Result.success(it) }, onFailure = { appFailure(ErrorCode.EXPORT_FAILED, "Export failed", cause = it) })
}

@Composable
private fun AndroidApp(
    vault: FileVaultStore,
    engine: YtDlpEngineAdapter,
    transcoder: FfmpegTranscoder,
    onExport: (VaultId, AndroidCollection, String) -> AppResult<ExportResult>,
) {
    var pass by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Locked") }
    var entries by remember { mutableStateOf<List<VaultEntry>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    fun refresh() { entries = vault.list().getOrElse { emptyList() } }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("OpenVault Media", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(pass, { pass = it }, label = { Text("Passphrase") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                // The store zeroizes the array it is handed (D10), so a fresh one
                // per click is all that is needed. The field itself is cleared on
                // success so the passphrase String does not stay in the Compose
                // state (D9); on failure it is kept so a typo can be corrected
                // without retyping.
                val p = pass.toCharArray()
                val r = if (vault.exists()) vault.unlock(p) else vault.initialize(p)
                status = r.fold({ "Unlocked" }, { err -> err.message ?: "Vault error" })
                if (r.isSuccess) { pass = ""; refresh() }
            }) { Text(if (vault.exists()) "Unlock" else "Init") }
            OutlinedButton(onClick = { vault.lock(); entries = emptyList(); status = "Locked" }) { Text("Lock") }
        }
        OutlinedTextField(url, { url = it }, label = { Text("URL (yt-dlp supported)") }, singleLine = true)
        Button(enabled = vault.isUnlocked && !busy && url.isNotBlank(), onClick = {
            busy = true; status = "Downloading 480-1280p mp4..."
            Thread {
                val job = DownloadJob(JobId(System.currentTimeMillis().toString()), url.trim(), requestedAtEpochMs = System.currentTimeMillis())
                val r = engine.download(job) { st -> status = st.toString() }
                val msg = r.fold({ art ->
                    val put = File(art.tempFilePath).inputStream().source().buffer().use { src -> vault.put(src, art.meta) }
                    File(art.tempFilePath).delete()
                    put.fold({ "Saved: ${art.meta.title}" }, { err -> err.message ?: "Save failed" })
                }, { it.message ?: "Failed" })
                status = msg; refresh(); busy = false
            }.start()
        }) { Text("Download to Vault") }
        Text(status, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.id.value }) { e ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(e.meta.title)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { busy = true; Thread { status = transcoder.toMp3(e.id).fold({"MP3 ready"},{"Fail: ${it.message}"}); refresh(); busy=false }.start() }) { Text("MP3") }
                            OutlinedButton(onClick = { busy = true; Thread { status = transcoder.toOgg(e.id).fold({"OGG ready"},{"Fail: ${it.message}"}); refresh(); busy=false }.start() }) { Text("OGG") }
                            OutlinedButton(onClick = { status = onExport(e.id, AndroidCollection.DOWNLOADS, e.meta.originalFileName ?: (e.meta.title+"."+e.meta.extension)).fold({"Exported Downloads"},{"${it.message}"}) }) { Text("Export DL") }
                            OutlinedButton(onClick = { status = onExport(e.id, AndroidCollection.MUSIC, e.meta.originalFileName ?: (e.meta.title+"."+e.meta.extension)).fold({"Exported Music"},{"${it.message}"}) }) { Text("Export Music") }
                        }
                    }
                }
            }
        }
    }
}

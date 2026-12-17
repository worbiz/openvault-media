package io.opencode.android

import android.os.Bundle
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
        val exporter = AndroidExportService(vault, contentResolver)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    AndroidApp(vault, engine, transcoder) { id, collection, name ->
                        exporter.export(id, ExportTarget.AndroidMedia(collection, name))
                    }
                }
            }
        }
    }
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

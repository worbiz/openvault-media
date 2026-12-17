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
import io.opencode.workflow.VaultWorkflow
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath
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
        // The workflow owns orchestration and state; this activity only wires
        // the concrete adapters and hands the composable the scope supplier.
        val workflow = VaultWorkflow(vault, engine, transcoder, exporter)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    AndroidApp(workflow)
                }
            }
        }
    }
}

@Composable
private fun AndroidApp(workflow: VaultWorkflow) {
    val scope = rememberCoroutineScope()
    var pass by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    val status by rememberDerivedStateOf { workflow.status.value }
    val entries by rememberDerivedStateOf { workflow.entries.value }
    val busy by rememberDerivedStateOf { workflow.busy.value }
    val unlocked by rememberDerivedStateOf { workflow.unlocked.value }
    val vaultExists by rememberDerivedStateOf { workflow.vaultExists.value }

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
                scope.launch { if (workflow.unlock(p).isSuccess) pass = "" }
            }, enabled = !busy) { Text(if (vaultExists) "Unlock" else "Init") }
            OutlinedButton(onClick = { scope.launch { workflow.lock() } }) { Text("Lock") }
        }
        OutlinedTextField(url, { url = it }, label = { Text("URL (yt-dlp supported)") }, singleLine = true)
        Button(enabled = unlocked && !busy && url.isNotBlank(), onClick = {
            scope.launch { workflow.download(url) }
        }) { Text("Download to Vault") }
        Text(status, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.id.value }) { e ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(e.meta.title)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(enabled = !busy, onClick = { scope.launch { workflow.toMp3(e.id) } }) { Text("MP3") }
                            OutlinedButton(enabled = !busy, onClick = { scope.launch { workflow.toOgg(e.id) } }) { Text("OGG") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val name = e.meta.originalFileName ?: (e.meta.title + "." + e.meta.extension)
                                scope.launch { workflow.export(e.id, ExportTarget.AndroidMedia(AndroidCollection.DOWNLOADS, name)) }
                            }) { Text("Export DL") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val name = e.meta.originalFileName ?: (e.meta.title + "." + e.meta.extension)
                                scope.launch { workflow.export(e.id, ExportTarget.AndroidMedia(AndroidCollection.MUSIC, name)) }
                            }) { Text("Export Music") }
                        }
                    }
                }
            }
        }
    }
}

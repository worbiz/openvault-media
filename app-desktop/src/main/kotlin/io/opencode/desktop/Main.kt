package io.opencode.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import io.opencode.engine.YtDlpEngineAdapter
import io.opencode.export.DesktopExportService
import io.opencode.media.FfmpegTranscoder
import io.opencode.vault.FileVaultStore
import io.opencode.vaultdomain.*
import io.opencode.workflow.VaultWorkflow
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath
import java.io.File

fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "OpenVault Media (Offline)") {
        MaterialTheme(colorScheme = darkColorScheme()) {
            Surface(Modifier.fillMaxSize()) {
                AppRoot()
            }
        }
    }
}

@Composable
private fun AppRoot() {
    val home = remember { File(System.getProperty("user.home"), ".openvault-media") }
    val vaultPath = remember { File(home, "vault").toOkioPath() }
    val vault = remember { FileVaultStore(vaultPath) }
    val export = remember { DesktopExportService(vault) }
    val engine = remember {
        YtDlpEngineAdapter(
            ytDlpPath = File(System.getenv("YTDLP_PATH") ?: "/usr/local/bin/yt-dlp"),
            ffmpegDir = System.getenv("FFMPEG_DIR")?.let { File(it) },
        )
    }
    val transcoder = remember { FfmpegTranscoder(File(System.getenv("FFMPEG_PATH") ?: "/usr/bin/ffmpeg"), vault) }
    // The workflow owns orchestration and state; this composable only supplies
    // the coroutine scope and the concrete adapters (plus the export paths).
    val workflow = remember { VaultWorkflow(vault, engine, transcoder, export) }
    val scope = rememberCoroutineScope()

    var pass by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val status by workflow.status.collectAsState()
    val entries by workflow.entries.collectAsState()
    val busy by workflow.busy.collectAsState()
    val unlocked by workflow.unlocked.collectAsState()
    val vaultExists by workflow.vaultExists.collectAsState()

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("OpenVault Media", style = MaterialTheme.typography.headlineSmall)
        Text("Local-only. Vault encrypted at rest. Engine: yt-dlp (all sites).", style = MaterialTheme.typography.bodySmall)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(pass, { pass = it }, label = { Text("Vault passphrase") }, singleLine = true, modifier = Modifier.weight(1f))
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

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(url, { url = it }, label = { Text("Video URL (any yt-dlp supported site)") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(enabled = unlocked && !busy && url.isNotBlank(), onClick = {
                scope.launch { workflow.download(url) }
            }) { Text("Download") }
        }

        Text(status, style = MaterialTheme.typography.bodySmall)

        Text("Vault items", style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.id.value }) { e ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(e.meta.title)
                        Text("${e.kind} • ${e.meta.extension} • ${e.meta.sizeBytes ?: 0} B", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                val dir = File(System.getProperty("user.home"), "Downloads"); dir.mkdirs()
                                val out = File(dir, (e.meta.originalFileName ?: (e.id.value + "." + e.meta.extension)))
                                scope.launch { workflow.export(e.id, ExportTarget.FilePath(out.absolutePath)) }
                            }) { Text("Export /Downloads") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val dir = File(System.getProperty("user.home"), "Music"); dir.mkdirs()
                                val out = File(dir, (e.meta.originalFileName ?: (e.id.value + "." + e.meta.extension)))
                                scope.launch { workflow.export(e.id, ExportTarget.FilePath(out.absolutePath)) }
                            }) { Text("Export /Music") }
                            OutlinedButton(enabled = !busy, onClick = { scope.launch { workflow.toMp3(e.id) } }) { Text("To MP3") }
                            OutlinedButton(enabled = !busy, onClick = { scope.launch { workflow.toOgg(e.id) } }) { Text("To OGG") }
                        }
                    }
                }
            }
        }
    }
}

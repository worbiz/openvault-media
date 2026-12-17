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
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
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

    var pass by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Vault locked. Set passphrase to init/unlock.") }
    var entries by remember { mutableStateOf<List<VaultEntry>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() { entries = vault.list().getOrElse { emptyList() } }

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
                val r = if (vault.exists()) vault.unlock(p) else vault.initialize(p)
                status = r.fold({ "Vault unlocked" }, { err -> err.message ?: "Vault error" })
                if (r.isSuccess) { pass = ""; refresh() }
            }, enabled = !busy) { Text(if (vault.exists()) "Unlock" else "Init") }
            OutlinedButton(onClick = { vault.lock(); entries = emptyList(); status = "Locked" }) { Text("Lock") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(url, { url = it }, label = { Text("Video URL (any yt-dlp supported site)") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(enabled = vault.isUnlocked && !busy && url.isNotBlank(), onClick = {
                busy = true; status = "Downloading (480-1280p mp4)…"
                Thread {
                    val job = DownloadJob(JobId(System.currentTimeMillis().toString()), url.trim(), requestedAtEpochMs = System.currentTimeMillis())
                    val res = engine.download(job) { st -> status = st.toString() }
                    val final: AppResult<String> = res.fold({ art ->
                        File(art.tempFilePath).source().buffer().use { src -> vault.put(src, art.meta) }
                            .onSuccess { File(art.tempFilePath).delete() }
                            .map { "Saved to vault: ${art.meta.title}" }
                    }, { Result.failure(it) })
                    status = final.fold({ msg -> msg }, { err -> err.message ?: "Failed" })
                    refresh(); busy = false
                }.start()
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
                            OutlinedButton(onClick = {
                                val dir = File(System.getProperty("user.home"), "Downloads"); dir.mkdirs()
                                val out = File(dir, (e.meta.originalFileName ?: (e.id.value + "." + e.meta.extension)))
                                status = export.export(e.id, ExportTarget.FilePath(out.absolutePath)).fold({ ok -> "Exported: ${ok.location}" }, { err -> err.message ?: "Export failed" })
                            }) { Text("Export /Downloads") }
                            OutlinedButton(onClick = {
                                val dir = File(System.getProperty("user.home"), "Music"); dir.mkdirs()
                                val out = File(dir, (e.meta.originalFileName ?: (e.id.value + "." + e.meta.extension)))
                                status = export.export(e.id, ExportTarget.FilePath(out.absolutePath)).fold({ ok -> "Exported: ${ok.location}" }, { err -> err.message ?: "Export failed" })
                            }) { Text("Export /Music") }
                            OutlinedButton(onClick = {
                                busy = true
                                Thread {
                                    status = transcoder.toMp3(e.id).fold({ _: VaultEntry -> "MP3 created" }, { err -> err.message ?: "MP3 failed" })
                                    refresh(); busy = false
                                }.start()
                            }) { Text("To MP3") }
                            OutlinedButton(onClick = {
                                busy = true
                                Thread {
                                    status = transcoder.toOgg(e.id).fold({ _: VaultEntry -> "OGG created" }, { err -> err.message ?: "OGG failed" })
                                    refresh(); busy = false
                                }.start()
                            }) { Text("To OGG") }
                        }
                    }
                }
            }
        }
    }
}

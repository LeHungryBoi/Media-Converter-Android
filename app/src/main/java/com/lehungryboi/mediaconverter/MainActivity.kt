package com.lehungryboi.mediaconverter

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class MediaPair(val title: String, val video: Uri, val audio: Uri, val detail: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MediaConverterScreen(intent) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MediaConverterScreen(initialIntent: Intent?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pairs by remember { mutableStateOf(emptyList<MediaPair>()) }
    var selected by remember { mutableStateOf<MediaPair?>(null) }
    val incoming = remember(initialIntent) { classifyIncomingUris(context, initialIntent) }
    var videoUri by remember { mutableStateOf(incoming.first) }
    var audioUri by remember { mutableStateOf(incoming.second) }
    var scanning by remember { mutableStateOf(false) }
    var converting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(if (incoming.first != null || incoming.second != null) "已接收分享檔案。確認音訊與影片來源後即可合併。" else "選擇可存取的下載資料夾，或從檔案管理器分享音訊與影片。") }
    var outputFile by remember { mutableStateOf<File?>(null) }
    var outputName by remember { mutableStateOf("converted_video.mp4") }

    fun shareOutput() {
        val file = outputFile ?: return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "分享影片"))
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            scanning = true
            status = "正在掃描下載資料夾…"
            scope.launch {
                val found = withContext(Dispatchers.IO) { scanPiliPlusFolder(context, treeUri) }
                pairs = found
                selected = found.firstOrNull()
                scanning = false
                status = if (found.isEmpty()) "沒有找到可合併的 video.m4s + audio.m4s。" else "找到 ${found.size} 組可合併的影音。"
            }
        }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            videoUri = uri
            status = "已選擇影片來源。"
        }
    }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            audioUri = uri
            status = "已選擇音訊來源。"
        }
    }
    val savePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        val source = outputFile
        if (uri != null && source != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val output = context.contentResolver.openOutputStream(uri) ?: error("無法建立輸出檔案")
                        output.use { stream -> source.inputStream().use { it.copyTo(stream) } }
                    }.isSuccess
                }
                status = if (ok) "已儲存到選擇的位置。" else "儲存失敗。"
            }
        }
    }

    fun startConversion(pair: MediaPair? = selected) {
        val video = pair?.video ?: videoUri
        val audio = pair?.audio ?: audioUri
        if (video == null || audio == null || converting) {
            status = "請先選擇一組影片與音訊。"
            return
        }
        converting = true
        outputFile = null
        status = "正在準備來源檔案…"
        scope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "converted").apply { mkdirs() }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val v = copyUriToCache(context, video, File(dir, "video_input.m4s"))
                    val a = copyUriToCache(context, audio, File(dir, "audio_input.m4s"))
                    Triple(v, a, File(dir, "media_$stamp.mp4"))
                }
            }
            if (prepared.isFailure) {
                converting = false
                status = "讀取來源檔案失敗：${prepared.exceptionOrNull()?.localizedMessage ?: "未知錯誤"}"
                return@launch
            }
            val (v, a, out) = prepared.getOrThrow()
            val command = "-y -i ${shellQuote(v.absolutePath)} -i ${shellQuote(a.absolutePath)} -map 0:v:0 -map 1:a:0 -c copy -movflags +faststart ${shellQuote(out.absolutePath)}"
            status = "正在合併音訊與影片…"
            FFmpegKit.executeAsync(command) { session ->
                val success = ReturnCode.isSuccess(session.returnCode)
                scope.launch {
                    converting = false
                    if (success && out.exists() && out.length() > 0L) {
                        outputFile = out
                        outputName = out.name
                        status = "轉換完成！檔案大小：${formatBytes(out.length())}"
                    } else {
                        val log = session.allLogsAsString.orEmpty()
                        status = "轉換失敗。來源可能缺少初始化資料，或影音編碼不相容。\n${log.takeLast(1000)}"
                    }
                }
            }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text("Media Converter", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { folderPicker.launch(null) }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "選擇下載資料夾")
                    }
                }
            )
        }) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("快速合併", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Text("將分開下載的音訊與影片合併成單一 MP4。使用 Stream Copy，不重新壓縮。")
                            Button(onClick = { folderPicker.launch(null) }, modifier = Modifier.fillMaxWidth(), enabled = !scanning && !converting) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (scanning) "掃描中…" else "掃描可存取的下載資料夾")
                            }
                        }
                    }
                }
                if (pairs.isNotEmpty()) {
                    item { Text("找到的影片（${pairs.size}）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
                    items(pairs) { pair ->
                        Card(
                            onClick = { selected = pair },
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected == pair) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                            )
                        ) {
                            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.VideoFile, contentDescription = null)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(pair.title, fontWeight = FontWeight.Medium)
                                    Text(pair.detail, style = MaterialTheme.typography.bodySmall)
                                }
                                RadioButton(selected == pair, onClick = { selected = pair })
                            }
                        }
                    }
                }
                item {
                    OutlinedCard {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("手動選擇檔案", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            OutlinedButton(onClick = { videoPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (videoUri == null) "選擇 video.m4s / 影片" else "已選擇影片來源")
                            }
                            OutlinedButton(onClick = { audioPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (audioUri == null) "選擇 audio.m4s / 音訊" else "已選擇音訊來源")
                            }
                            Button(onClick = { startConversion(null) }, modifier = Modifier.fillMaxWidth(), enabled = videoUri != null && audioUri != null && !converting) {
                                Text("合併手動選取的檔案")
                            }
                        }
                    }
                }
                item {
                    Button(onClick = { startConversion() }, modifier = Modifier.fillMaxWidth().height(54.dp), enabled = selected != null && !converting) {
                        Text(if (converting) "轉換中…" else "合併選取的影片")
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("狀態", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(status, style = MaterialTheme.typography.bodyMedium)
                            if (converting) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (outputFile != null) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { shareOutput() }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Default.Share, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("分享")
                                    }
                                    OutlinedButton(onClick = { savePicker.launch(outputName) }, modifier = Modifier.weight(1f)) {
                                        Text("另存檔案")
                                    }
                                }
                            }
                        }
                    }
                }
                item {
                    Text(
                        "提示：Android 11 以上通常會封鎖一般 App 直接瀏覽 Android/data。若 PiliPlus 無法直接分享，請用有權限的檔案管理器同時分享 audio.m4s 與 video.m4s。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private fun classifyIncomingUris(context: Context, intent: Intent?): Pair<Uri?, Uri?> {
    if (intent == null) return null to null
    val uris = mutableListOf<Uri>()
    when (intent.action) {
        Intent.ACTION_SEND -> {
            @Suppress("DEPRECATION")
            (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::add)
            intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add) }
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            @Suppress("DEPRECATION")
            (intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::addAll)
            intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add) }
        }
    }
    val unique = uris.distinct()
    var video: Uri? = null
    var audio: Uri? = null
    unique.forEach { uri ->
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
            }.orEmpty()
        }.getOrDefault("").lowercase(Locale.ROOT)
        when {
            name.contains("video") || name.endsWith(".mp4") || name.endsWith(".mkv") || name.endsWith(".mov") -> video = uri
            name.contains("audio") || name.endsWith(".m4a") || name.endsWith(".aac") || name.endsWith(".mp3") -> audio = uri
            name.endsWith(".m4s") && video == null -> video = uri
            name.endsWith(".m4s") && audio == null -> audio = uri
        }
    }
    return video to audio
}

private fun scanPiliPlusFolder(context: Context, treeUri: Uri): List<MediaPair> {
    val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
    val found = mutableListOf<MediaPair>()
    root.listFiles().filter { it.isDirectory && it.name.orEmpty().matches(Regex("\\d{10,20}")) }.forEach { videoDir ->
        videoDir.listFiles().filter { it.isDirectory && it.name.orEmpty().startsWith("c_") }.forEach { cidDir ->
            cidDir.listFiles().filter { it.isDirectory && it.name.orEmpty().matches(Regex("\\d+")) }.forEach { qualityDir ->
                val video = qualityDir.findFile("video.m4s")
                val audio = qualityDir.findFile("audio.m4s")
                if (video != null && audio != null && video.isFile && audio.isFile) {
                    found += MediaPair(
                        title = "${videoDir.name} · ${cidDir.name}",
                        video = video.uri,
                        audio = audio.uri,
                        detail = "畫質 ID ${qualityDir.name}"
                    )
                }
            }
        }
    }
    return found
}

private fun copyUriToCache(context: Context, uri: Uri, target: File): File {
    val input = context.contentResolver.openInputStream(uri) ?: error("無法開啟來源檔案")
    input.use { source -> target.outputStream().use { source.copyTo(it) } }
    return target
}

private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
private fun formatBytes(bytes: Long): String = if (bytes >= 1024L * 1024L) {
    String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
} else {
    String.format(Locale.US, "%.0f KB", bytes / 1024.0)
}

package com.lehungryboi.mediaconverter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

private const val PILIPLUS_DOWNLOAD_DIR =
    "/storage/emulated/0/Android/data/com.example.piliplus/files/download"

private data class MediaPair(
    val title: String,
    val detail: String,
    val videoUri: Uri? = null,
    val audioUri: Uri? = null,
    val videoPath: String? = null,
    val audioPath: String? = null,
    val coverUri: Uri? = null,
    val coverFile: File? = null,
    val coverUrl: String? = null
) {
    val stableKey: String
        get() = videoPath ?: videoUri?.toString() ?: "$title|$detail"
}

private const val PREFS_NAME = "media_converter_settings"
private const val PREF_SCAN_MODE = "scan_mode"
private const val PREF_SCAN_FOLDER_URI = "scan_folder_uri"
private const val SCAN_MODE_ROOT = "root"
private const val SCAN_MODE_FOLDER = "folder"

private object ThumbnailMemoryCache {
    private val cache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bitmap: Bitmap) { cache.put(key, bitmap) }
}

private data class MediaPresentation(
    val title: String,
    val detail: String,
    val coverUrl: String?
)

private data class RootCommandResult(val exitCode: Int, val output: String)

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
    val preferences = remember(context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    var pairs by remember { mutableStateOf(emptyList<MediaPair>()) }
    var selected by remember { mutableStateOf<MediaPair?>(null) }
    val incoming = remember(initialIntent) { classifyIncomingUris(context, initialIntent) }
    var videoUri by remember { mutableStateOf(incoming.first) }
    var audioUri by remember { mutableStateOf(incoming.second) }
    var scanning by remember { mutableStateOf(false) }
    var converting by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var scanMode by remember {
        mutableStateOf(preferences.getString(PREF_SCAN_MODE, SCAN_MODE_ROOT) ?: SCAN_MODE_ROOT)
    }
    var scanFolderUri by remember {
        mutableStateOf(preferences.getString(PREF_SCAN_FOLDER_URI, null)?.let(Uri::parse))
    }
    var status by remember {
        mutableStateOf(
            if (incoming.first != null || incoming.second != null) {
                "已接收分享檔案。確認兩個來源後即可合併。"
            } else {
                "正在載入影片…"
            }
        )
    }
    var outputFile by remember { mutableStateOf<File?>(null) }
    var outputName by remember { mutableStateOf("converted_video.mp4") }

    fun scanSavedSource() {
        if (scanning || converting) return
        val activeMode = scanMode
        val activeFolder = scanFolderUri
        if (activeMode == SCAN_MODE_FOLDER && activeFolder == null) {
            status = "請先到設定選擇 PiliPlus 下載資料夾。"
            settingsOpen = true
            return
        }

        scanning = true
        status = if (pairs.isEmpty()) "正在掃描影片…" else "正在更新影片列表…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (activeMode == SCAN_MODE_ROOT) {
                        scanPiliPlusWithRoot(context)
                    } else {
                        scanPiliPlusFolder(context, requireNotNull(activeFolder))
                    }
                }
            }
            scanning = false
            result.onSuccess { found ->
                pairs = found
                selected = selected?.let { current ->
                    found.firstOrNull { it.stableKey == current.stableKey }
                } ?: found.firstOrNull()
                status = if (found.isEmpty()) {
                    "沒有找到可合併的影片。確認 PiliPlus 下載目錄裡有完整的音訊與影片檔案。"
                } else {
                    "已載入 ${found.size} 部影片。"
                }
            }.onFailure { error ->
                status = "掃描失敗：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (incoming.first == null && incoming.second == null) scanSavedSource()
    }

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
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            scanFolderUri = treeUri
            scanMode = SCAN_MODE_FOLDER
            preferences.edit()
                .putString(PREF_SCAN_FOLDER_URI, treeUri.toString())
                .putString(PREF_SCAN_MODE, SCAN_MODE_FOLDER)
                .apply()
            settingsOpen = false
            scanSavedSource()
        }
    }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            videoUri = uri
            status = "已選擇影片來源。"
        }
    }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            audioUri = uri
            status = "已選擇音訊來源。"
        }
    }
    val savePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        val source = outputFile
        if (uri != null && source != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: error("無法建立輸出檔案")
                        output.use { stream ->
                            source.inputStream().use { input -> input.copyTo(stream) }
                        }
                    }
                }
                status = if (result.isSuccess) {
                    "已儲存到選擇的位置。"
                } else {
                    "儲存失敗：${result.exceptionOrNull()?.message ?: "未知錯誤"}"
                }
            }
        }
    }

    fun startConversion(pair: MediaPair? = selected) {
        if (converting) return
        val sourcePair = pair
        val sourceVideoUri = sourcePair?.videoUri ?: if (sourcePair == null) videoUri else null
        val sourceAudioUri = sourcePair?.audioUri ?: if (sourcePair == null) audioUri else null
        val sourceVideoPath = sourcePair?.videoPath
        val sourceAudioPath = sourcePair?.audioPath

        val hasVideo = sourceVideoPath != null || sourceVideoUri != null
        val hasAudio = sourceAudioPath != null || sourceAudioUri != null
        if (!hasVideo || !hasAudio) {
            status = "請先選擇一組影片與音訊。"
            return
        }

        converting = true
        outputFile = null
        status = "正在準備來源檔案…"
        scope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.filesDir, "converted").apply { mkdirs() }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val videoInput = File(dir, "video_input.m4s")
                    val audioInput = File(dir, "audio_input.m4s")

                    if (sourceVideoPath != null) {
                        copyRootFileToApp(sourceVideoPath, videoInput)
                    } else {
                        copyUriToFile(context, requireNotNull(sourceVideoUri), videoInput)
                    }
                    if (sourceAudioPath != null) {
                        copyRootFileToApp(sourceAudioPath, audioInput)
                    } else {
                        copyUriToFile(context, requireNotNull(sourceAudioUri), audioInput)
                    }

                    val normalizedVideo = normalizeM4sIfNeeded(videoInput)
                    val normalizedAudio = normalizeM4sIfNeeded(audioInput)
                    val outputStem = sourcePair?.title?.let(::safeFileName) ?: "converted_video"
                    val output = File(dir, "${outputStem}_$stamp.mp4")
                    Triple(normalizedVideo, normalizedAudio, output)
                }
            }

            if (prepared.isFailure) {
                converting = false
                status = "讀取來源檔案失敗：${prepared.exceptionOrNull()?.message ?: "未知錯誤"}"
                return@launch
            }

            val (videoInput, audioInput, output) = prepared.getOrThrow()
            val command = buildString {
                append("-y ")
                append("-i ${shellQuote(videoInput.absolutePath)} ")
                append("-i ${shellQuote(audioInput.absolutePath)} ")
                append("-map 0:v:0 -map 1:a:0 -c copy -movflags +faststart ")
                append(shellQuote(output.absolutePath))
            }

            status = "正在無損合併音訊與影片…"
            FFmpegKit.executeAsync(command) { session ->
                val success = ReturnCode.isSuccess(session.returnCode)
                scope.launch {
                    converting = false
                    if (success && output.exists() && output.length() > 0L) {
                        outputFile = output
                        outputName = output.name
                        status = "轉換完成！${formatBytes(output.length())}，已保存在 App 內部儲存空間。"
                    } else {
                        val log = session.allLogsAsString.orEmpty()
                        status = "FFmpeg 合併失敗。請檢查 M4S 檔案是否完整及其容器格式。\n${log.takeLast(1400)}"
                    }
                }
            }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Media Converter", fontWeight = FontWeight.Bold)
                            Text(
                                "v${BuildConfig.VERSION_NAME}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { scanSavedSource() },
                            enabled = !scanning && !converting
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "重新整理影片")
                        }
                        IconButton(onClick = { settingsOpen = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "設定")
                        }
                    }
                )
            }
        ) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item(key = "feed-heading") {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "影片",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            if (scanning) "更新中…" else "${pairs.size} 部",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (scanning) {
                    item(key = "scan-progress") {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }

                if (pairs.isEmpty() && !scanning) {
                    item(key = "empty-feed") {
                        OutlinedCard {
                            Column(
                                Modifier.fillMaxWidth().padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text("目前沒有影片", fontWeight = FontWeight.SemiBold)
                                Text(
                                    status,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(onClick = { scanSavedSource() }) {
                                    Icon(Icons.Default.Refresh, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("重新整理")
                                }
                            }
                        }
                    }
                }

                if (pairs.isNotEmpty()) {
                    item {
                        Text(
                            "找到的影片（${pairs.size}）",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    items(pairs, key = { it.stableKey }, contentType = { "media" }) { pair ->
                        Card(
                            onClick = { selected = pair },
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected == pair) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            )
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                MediaThumbnail(
                                    pair = pair,
                                    modifier = Modifier
                                        .width(116.dp)
                                        .height(78.dp)
                                        .clip(MaterialTheme.shapes.medium)
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(
                                    Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Text(
                                        pair.title,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        pair.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                RadioButton(
                                    selected = selected == pair,
                                    onClick = { selected = pair }
                                )
                            }
                        }
                    }
                    item {
                        Button(
                            onClick = { startConversion(selected) },
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                            enabled = selected != null && !converting
                        ) {
                            Text(if (converting) "轉換中…" else "合併選取的影片")
                        }
                    }
                }

                item {
                    OutlinedCard {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "手動選擇檔案",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            OutlinedButton(
                                onClick = { videoPicker.launch(arrayOf("*/*")) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (videoUri == null) "選擇 video.m4s / 影片" else "已選擇影片來源")
                            }
                            OutlinedButton(
                                onClick = { audioPicker.launch(arrayOf("*/*")) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (audioUri == null) "選擇 audio.m4s / 音訊" else "已選擇音訊來源")
                            }
                            Button(
                                onClick = { startConversion(null) },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = videoUri != null && audioUri != null && !converting
                            ) {
                                Text("合併手動選取的檔案")
                            }
                        }
                    }
                }

                item {
                    Card {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "狀態",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(status, style = MaterialTheme.typography.bodyMedium)
                            if (converting) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            if (outputFile != null) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { shareOutput() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Share, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("分享")
                                    }
                                    OutlinedButton(
                                        onClick = { savePicker.launch(outputName) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("另存檔案")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (settingsOpen) {
            AlertDialog(
                onDismissRequest = { settingsOpen = false },
                title = { Text("設定") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "掃描方式",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = scanMode == SCAN_MODE_ROOT,
                                onClick = {
                                    scanMode = SCAN_MODE_ROOT
                                    preferences.edit().putString(PREF_SCAN_MODE, SCAN_MODE_ROOT).apply()
                                    settingsOpen = false
                                    scanSavedSource()
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("Root 直接存取", fontWeight = FontWeight.Medium)
                                Text(
                                    "自動掃描 PiliPlus 預設下載路徑",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = scanMode == SCAN_MODE_FOLDER,
                                onClick = {
                                    scanMode = SCAN_MODE_FOLDER
                                    preferences.edit().putString(PREF_SCAN_MODE, SCAN_MODE_FOLDER).apply()
                                    if (scanFolderUri != null) {
                                        settingsOpen = false
                                        scanSavedSource()
                                    }
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("Android 資料夾權限", fontWeight = FontWeight.Medium)
                                Text(
                                    "使用系統資料夾選擇器授權一次，之後自動沿用",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (scanMode == SCAN_MODE_FOLDER) {
                            OutlinedButton(
                                onClick = { folderPicker.launch(null) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (scanFolderUri == null) "選擇 PiliPlus 下載資料夾"
                                    else "更換已授權的資料夾"
                                )
                            }
                            if (scanFolderUri != null) {
                                Text(
                                    "資料夾權限已儲存。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Divider()
                        Text(
                            "版本 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { settingsOpen = false }) {
                        Text("完成")
                    }
                }
            )
        }
    }
}

@Composable
private fun MediaThumbnail(pair: MediaPair, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val cacheKey = remember(pair.coverFile, pair.coverUri, pair.coverUrl) {
        when {
            pair.coverFile != null ->
                "file:${pair.coverFile.absolutePath}:${pair.coverFile.length()}:${pair.coverFile.lastModified()}"
            pair.coverUri != null -> "uri:${pair.coverUri}"
            else -> "url:${pair.coverUrl.orEmpty()}"
        }
    }
    var bitmap by remember(cacheKey) {
        mutableStateOf<ImageBitmap?>(null)
    }

    LaunchedEffect(cacheKey) {
        bitmap = withContext(Dispatchers.IO) {
            loadCachedThumbnail(context, pair, cacheKey)?.asImageBitmap()
        }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = "影片縮圖",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Icon(
                Icons.Default.VideoFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun loadCachedThumbnail(context: Context, pair: MediaPair, cacheKey: String): Bitmap? {
    ThumbnailMemoryCache.get(cacheKey)?.let { return it }

    val bitmap = runCatching {
        when {
            pair.coverFile?.isFile == true ->
                decodeSampledBitmap { pair.coverFile.inputStream() }
            pair.coverUri != null ->
                decodeSampledBitmap { context.contentResolver.openInputStream(pair.coverUri) }
            !pair.coverUrl.isNullOrBlank() -> {
                val cachedFile = downloadThumbnailToCache(context, pair.coverUrl)
                cachedFile?.let { decodeSampledBitmap { it.inputStream() } }
            }
            else -> null
        }
    }.getOrNull()

    if (bitmap != null) ThumbnailMemoryCache.put(cacheKey, bitmap)
    return bitmap
}

private fun decodeSampledBitmap(openStream: () -> InputStream?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openStream()?.use { BitmapFactory.decodeStream(it, null, bounds) }

    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    while (
        bounds.outWidth / (sampleSize * 2) >= 360 &&
        bounds.outHeight / (sampleSize * 2) >= 240
    ) {
        sampleSize *= 2
    }

    val options = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.RGB_565
        inDither = true
    }
    return openStream()?.use { BitmapFactory.decodeStream(it, null, options) }
}

private fun downloadThumbnailToCache(context: Context, imageUrl: String): File? {
    val directory = File(context.cacheDir, "remote-thumbnails").apply { mkdirs() }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(imageUrl.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    val target = File(directory, "$digest.jpg")
    if (target.isFile && target.length() > 0L) return target

    val temporary = File(directory, "$digest.tmp")
    val connection = URL(imageUrl).openConnection() as? HttpURLConnection ?: return null
    try {
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.instanceFollowRedirects = true
        connection.connect()
        if (connection.responseCode !in 200..299) return null
        connection.inputStream.use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        if (temporary.length() <= 0L) {
            temporary.delete()
            return null
        }
        if (target.exists()) target.delete()
        if (!temporary.renameTo(target)) {
            temporary.copyTo(target, overwrite = true)
            temporary.delete()
        }
        return target.takeIf { it.isFile && it.length() > 0L }
    } finally {
        connection.disconnect()
    }
}

private fun scanPiliPlusWithRoot(context: Context): List<MediaPair> {
    val root = PILIPLUS_DOWNLOAD_DIR
    val identity = runRootCommand("id")
    check(identity.exitCode == 0 && identity.output.contains("uid=0")) {
        "沒有取得 Root 權限。請在 Magisk / KernelSU 的授權視窗允許 Media Converter。輸出：${identity.output.take(300)}"
    }

    val command = """
        [ -d ${shellQuote(root)} ] || { echo PILIPLUS_DOWNLOAD_DIR_NOT_FOUND; exit 44; }
        find ${shellQuote(root)} -mindepth 4 -maxdepth 4 -type f \( -name 'video.m4s' -o -name 'audio.m4s' \) -print
    """.trimIndent()
    val result = runRootCommand(command)
    check(result.exitCode == 0) {
        if (result.output.contains("PILIPLUS_DOWNLOAD_DIR_NOT_FOUND")) {
            "找不到 PiliPlus 下載目錄：$root"
        } else {
            "Root 目錄掃描失敗（exit ${result.exitCode}）：${result.output.take(500)}"
        }
    }

    val paths = result.output.lineSequence()
        .map { it.trim() }
        .filter { it.endsWith("/video.m4s") || it.endsWith("/audio.m4s") }
        .toList()
    val thumbnailDir = File(context.cacheDir, "piliplus-thumbnails").apply { mkdirs() }
    val thumbnailCache = mutableMapOf<String, File?>()

    return paths.groupBy { File(it).parent }.mapNotNull { (directory, members) ->
        val video = members.firstOrNull { it.endsWith("/video.m4s") } ?: return@mapNotNull null
        val audio = members.firstOrNull { it.endsWith("/audio.m4s") } ?: return@mapNotNull null
        val qualityDir = File(directory)
        val cidDir = qualityDir.parentFile ?: return@mapNotNull null
        val videoId = cidDir.parentFile?.name.orEmpty()
        val cid = cidDir.name.removePrefix("c_")
        val quality = qualityDir.name

        val presentation = parseMediaPresentation(
            entryJson = readRootTextFileOrNull(File(cidDir, "entry.json").absolutePath),
            indexJson = readRootTextFileOrNull(File(qualityDir, "index.json").absolutePath),
            fallbackTitle = videoId,
            quality = quality,
        )
        val thumbnailKey = cidDir.absolutePath
        val thumbnail = if (thumbnailCache.containsKey(thumbnailKey)) {
            thumbnailCache[thumbnailKey]
        } else {
            val sourceCover = File(cidDir, "cover.jpg")
            val targetCover = File(
                thumbnailDir,
                "${safeFileName(videoId)}_${safeFileName(cid)}.jpg"
            )
            val copied = if (runRootCommand("test -f ${shellQuote(sourceCover.absolutePath)}").exitCode == 0) {
                runCatching {
                    copyRootFileToApp(sourceCover.absolutePath, targetCover)
                    targetCover.takeIf { it.exists() && it.length() > 0L }
                }.getOrNull()
            } else null
            thumbnailCache[thumbnailKey] = copied
            copied
        }

        MediaPair(
            title = presentation.title,
            detail = presentation.detail,
            videoPath = video,
            audioPath = audio,
            coverFile = thumbnail,
            coverUrl = presentation.coverUrl
        )
    }.sortedWith(compareBy<MediaPair> { it.title.lowercase(Locale.ROOT) }.thenBy { it.detail })
}

private fun scanPiliPlusFolder(context: Context, treeUri: Uri): List<MediaPair> {
    val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
    val found = mutableListOf<MediaPair>()
    root.listFiles()
        .filter { it.isDirectory && it.name.orEmpty().matches(Regex("\\d{10,20}")) }
        .forEach { videoDir ->
            videoDir.listFiles()
                .filter { it.isDirectory && it.name.orEmpty().startsWith("c_") }
                .forEach { cidDir ->
                    val entryFile = cidDir.findFile("entry.json")
                    val coverFile = cidDir.findFile("cover.jpg")
                    val entryJson = entryFile?.let { readDocumentText(context, it) }
                    cidDir.listFiles()
                        .filter { it.isDirectory && it.name.orEmpty().matches(Regex("\\d+")) }
                        .forEach { qualityDir ->
                            val video = qualityDir.findFile("video.m4s")
                            val audio = qualityDir.findFile("audio.m4s")
                            if (video != null && audio != null && video.isFile && audio.isFile) {
                                val indexJson = qualityDir.findFile("index.json")
                                    ?.let { readDocumentText(context, it) }
                                val presentation = parseMediaPresentation(
                                    entryJson = entryJson,
                                    indexJson = indexJson,
                                    fallbackTitle = videoDir.name.orEmpty(),
                                    quality = qualityDir.name.orEmpty(),
                                )
                                found += MediaPair(
                                    title = presentation.title,
                                    detail = presentation.detail,
                                    videoUri = video.uri,
                                    audioUri = audio.uri,
                                    coverUri = coverFile?.uri,
                                    coverUrl = presentation.coverUrl
                                )
                            }
                        }
                }
        }
    return found.sortedWith(compareBy<MediaPair> { it.title.lowercase(Locale.ROOT) }.thenBy { it.detail })
}

private fun readRootTextFileOrNull(path: String): String? {
    val result = runRootCommand("cat -- ${shellQuote(path)}")
    return result.output.takeIf { result.exitCode == 0 && it.isNotBlank() }
}

private fun readDocumentText(context: Context, document: DocumentFile): String? =
    runCatching {
        context.contentResolver.openInputStream(document.uri)
            ?.bufferedReader()
            ?.use { it.readText() }
    }.getOrNull()

private fun parseMediaPresentation(
    entryJson: String?,
    indexJson: String?,
    fallbackTitle: String,
    quality: String
): MediaPresentation {
    val entry = entryJson?.let { runCatching { JSONObject(it) }.getOrNull() }
    val index = indexJson?.let { runCatching { JSONObject(it) }.getOrNull() }
    val page = entry?.optJSONObject("page_data")
    val title = listOf(
        entry?.optString("title"),
        page?.optString("part"),
        entry?.optString("download_subtitle")
    ).firstOrNull { !it.isNullOrBlank() && !it.equals("null", ignoreCase = true) }
        ?: fallbackTitle

    val qualityLabel = entry?.optString("quality_pithy_description")
        ?.takeIf { !it.isNullOrBlank() && !it.equals("null", ignoreCase = true) }
        ?: "畫質 ID $quality"
    val videoInfo = index?.optJSONArray("video")?.optJSONObject(0)
    val width = videoInfo?.optInt("width", 0) ?: 0
    val height = videoInfo?.optInt("height", 0) ?: 0
    val duration = index?.optInt("duration", 0)?.takeIf { it > 0 }
        ?: entry?.optInt("total_time_milli", 0)?.div(1000)?.takeIf { it > 0 }

    val details = buildList {
        add(qualityLabel)
        if (width > 0 && height > 0) add("${width}×$height")
        if (duration != null) add(formatDuration(duration))
    }.joinToString(" · ")

    val coverUrl = entry?.optString("cover")
        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }

    return MediaPresentation(title = title, detail = details, coverUrl = coverUrl)
}

private fun formatDuration(totalSeconds: Int): String {
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes > 0) String.format(Locale.US, "%d:%02d", minutes, seconds)
    else String.format(Locale.US, "0:%02d", seconds)
}

private fun classifyIncomingUris(context: Context, intent: Intent?): Pair<Uri?, Uri?> {
    if (intent == null) return null to null
    val uris = mutableListOf<Uri>()
    when (intent.action) {
        Intent.ACTION_SEND -> {
            @Suppress("DEPRECATION")
            (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::add)
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
            }
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            @Suppress("DEPRECATION")
            (intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::addAll)
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
            }
        }
    }

    var video: Uri? = null
    var audio: Uri? = null
    uris.distinct().forEach { uri ->
        val name = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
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

private fun copyUriToFile(context: Context, uri: Uri, target: File) {
    val input = context.contentResolver.openInputStream(uri) ?: error("無法開啟來源檔案")
    input.use { source -> target.outputStream().use { source.copyTo(it) } }
}

/*
 * Some Bilibili M4S cache variants prepend a 9-byte private header before
 * the first ISO-BMFF box. Only remove it when the box signature is detected
 * exactly at byte 13 and not at the normal byte-4 position.
 */
private fun normalizeM4sIfNeeded(input: File): File {
    val boxTypes = setOf("ftyp", "styp", "moof", "sidx", "free")
    val skipPrefix = java.io.RandomAccessFile(input, "r").use { file ->
        if (file.length() < 17L) return@use false
        val normal = ByteArray(4)
        val shifted = ByteArray(4)
        file.seek(4L)
        file.readFully(normal)
        file.seek(13L)
        file.readFully(shifted)
        val normalType = normal.toString(Charsets.US_ASCII)
        val shiftedType = shifted.toString(Charsets.US_ASCII)
        normalType !in boxTypes && shiftedType in boxTypes
    }
    if (!skipPrefix) return input

    val normalized = File(input.parentFile, input.nameWithoutExtension + "_normalized.m4s")
    java.io.FileInputStream(input).use { source ->
        var remaining = 9L
        while (remaining > 0L) {
            val skipped = source.skip(remaining)
            if (skipped <= 0L) error("無法略過 M4S 私有標頭")
            remaining -= skipped
        }
        normalized.outputStream().use { destination -> source.copyTo(destination) }
    }
    return normalized
}

private fun safeFileName(value: String): String {
    val cleaned = value.replace(Regex("[\\\\/:*?\\\"<>|]"), "_")
        .trim()
        .take(80)
    return cleaned.ifBlank { "converted_video" }
}

private fun copyRootFileToApp(sourcePath: String, target: File) {
    val uid = Process.myUid()
    val command = "cp -- ${shellQuote(sourcePath)} ${shellQuote(target.absolutePath)} && " +
        "chown $uid:$uid ${shellQuote(target.absolutePath)} && " +
        "chmod 600 ${shellQuote(target.absolutePath)}"
    val result = runRootCommand(command)
    check(result.exitCode == 0 && target.exists() && target.length() > 0L) {
        "Root 無法讀取來源檔案：$sourcePath。 ${result.output.take(400)}"
    }
}

private fun runRootCommand(command: String): RootCommandResult {
    val process = ProcessBuilder("su", "-c", command)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    val exitCode = process.waitFor()
    return RootCommandResult(exitCode, output)
}

private fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

private fun formatBytes(bytes: Long): String = if (bytes >= 1024L * 1024L) {
    String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
} else {
    String.format(Locale.US, "%.0f KB", bytes / 1024.0)
}

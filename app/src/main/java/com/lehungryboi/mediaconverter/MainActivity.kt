package com.lehungryboi.mediaconverter

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val PREFS_NAME = "media_converter_settings"
private const val PREF_SCAN_MODE = "scan_mode"
private const val PREF_SCAN_FOLDER_URI = "scan_folder_uri"
private const val SCAN_MODE_ROOT = "root"
private const val SCAN_MODE_FOLDER = "folder"

private data class PendingConversion(val pair: MediaPair?, val sourceBytes: Long)
private data class PreparedInput(
    val url: String,
    val pipePath: String? = null,
    val rootProcess: Process? = null,
    val writerThread: Thread? = null
)
private data class PreparedConversion(
    val video: PreparedInput,
    val audio: PreparedInput?,
    val outputUrl: String
)

private data class MemorySnapshot(
    val processPssBytes: Long,
    val javaHeapUsedBytes: Long,
    val javaHeapMaxBytes: Long,
    val outputAllocatedBytes: Long,
    val outputLogicalBytes: Long,
    val outputSessions: Int,
    val activeReaders: Int,
    val openDescriptors: Int,
    val deferredReleaseBytes: Long,
    val deferredReleaseSessions: Int,
    val thumbnailCacheBytes: Long
)

private fun sampleMemorySnapshot(
    includePss: Boolean = true,
    fallbackPssBytes: Long = 0L
): MemorySnapshot {
    val runtime = Runtime.getRuntime()
    val heapUsed = runtime.totalMemory() - runtime.freeMemory()
    val output = RamOutputStore.memoryStats()
    return MemorySnapshot(
        processPssBytes = if (includePss) Debug.getPss().toLong() * 1024L else fallbackPssBytes,
        javaHeapUsedBytes = heapUsed,
        javaHeapMaxBytes = runtime.maxMemory(),
        outputAllocatedBytes = output.allocatedBytes,
        outputLogicalBytes = output.logicalBytes,
        outputSessions = output.sessionCount,
        activeReaders = output.activeReaders,
        openDescriptors = output.openDescriptors,
        deferredReleaseBytes = output.deferredReleaseBytes,
        deferredReleaseSessions = output.deferredReleaseSessions,
        thumbnailCacheBytes = ThumbnailMemoryCache.cacheBytes()
    )
}

private const val RAM_WARNING_BYTES = 64L * 1024L * 1024L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MediaConverterScreen(intent) }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isChangingConfigurations) {
            ThumbnailLoader.cancelPrefetch()
            RootShell.close()
        }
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
    var outputReady by remember { mutableStateOf(false) }
    var outputSourceKey by remember { mutableStateOf<String?>(null) }
    var shareAfterConversion by remember { mutableStateOf(false) }
    var outputSizeBytes by remember { mutableStateOf(0L) }
    var outputName by remember { mutableStateOf("converted_video.mp4") }
    var outputSessionId by remember { mutableStateOf<String?>(null) }
    var pendingExportPair by remember { mutableStateOf<MediaPair?>(null) }
    var memoryDialogOpen by remember { mutableStateOf(false) }
    var memorySnapshot by remember { mutableStateOf(sampleMemorySnapshot(includePss = false)) }
    var pendingLargeConversion by remember { mutableStateOf<PendingConversion?>(null) }
    var scanGeneration by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
        while (true) {
            memorySnapshot = withContext(Dispatchers.Default) {
                sampleMemorySnapshot(includePss = true)
            }
            delay(1000)
        }
    }

    fun scanSavedSource() {
        if (scanning || converting) return
        val activeMode = scanMode
        val activeFolder = scanFolderUri
        if (activeMode == SCAN_MODE_FOLDER && activeFolder == null) {
            status = "請先到設定選擇 PiliPlus / PiliNara 下載資料夾。"
            settingsOpen = true
            return
        }

        val existingByKey = pairs.associateBy { it.stableKey }
        scanning = true
        status = if (pairs.isEmpty()) "正在掃描影片…" else "正在更新影片列表…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (activeMode == SCAN_MODE_ROOT) {
                        scanPiliPlusWithRoot(existingByKey)
                    } else {
                        scanPiliPlusFolder(context, requireNotNull(activeFolder), existingByKey)
                    }
                }
            }
            scanning = false
            result.onSuccess { found ->
                ThumbnailLoader.cancelPrefetch(clearFailures = true)
                pairs = found
                scanGeneration++
                selected = selected?.let { current ->
                    found.firstOrNull { it.stableKey == current.stableKey }
                }
                status = if (found.isEmpty()) {
                    "沒有找到可合併的影片。確認 PiliPlus / PiliNara 下載目錄裡有完整的影片檔案。"
                } else {
                    ""
                }
            }.onFailure { error ->
                status = "掃描失敗：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (incoming.first == null && incoming.second == null) scanSavedSource()
    }

    LaunchedEffect(scanGeneration, listState) {
        if (pairs.isEmpty()) {
            ThumbnailLoader.cancelPrefetch()
            return@LaunchedEffect
        }
        val keyToIndex = pairs.withIndex().associate { it.value.stableKey to it.index }
        fun visibleMediaRange(): Pair<Int, Int>? {
            var first = -1
            var last = -1
            for (info in listState.layoutInfo.visibleItemsInfo) {
                if (info.contentType != "media") continue
                val index = keyToIndex[info.key] ?: continue
                if (first < 0) first = index
                last = index
            }
            return if (first >= 0) first to last else null
        }

        val initialRange = visibleMediaRange() ?: (0 to minOf(pairs.lastIndex, 7))
        ThumbnailLoader.updatePrefetchWindow(context, pairs, initialRange.first, initialRange.second)

        snapshotFlow { visibleMediaRange() }
            .distinctUntilChanged()
            .collect { range ->
                if (range != null) {
                    ThumbnailLoader.updatePrefetchWindow(context, pairs, range.first, range.second)
                }
            }
    }

    fun shareOutput() {
        if (!outputReady) return
        val sessionId = outputSessionId ?: return
        val uri = RamMediaProvider.contentUri(context, sessionId)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, outputName, uri)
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

    fun startConversion(
        pair: MediaPair?,
        exportUri: Uri? = null,
        allowLarge: Boolean = false
    ) {
        if (converting) return
        val isExport = exportUri != null
        shareAfterConversion = !isExport
        val sourcePair = pair
        val sourceVideoUri = sourcePair?.videoUri ?: if (sourcePair == null) videoUri else null
        val sourceAudioUri = sourcePair?.audioUri ?: if (sourcePair == null) audioUri else null
        val sourceVideoPath = sourcePair?.videoPath
        val sourceAudioPath = sourcePair?.audioPath

        val hasVideoSource = sourceVideoPath != null || sourceVideoUri != null
        val hasAudioSource = sourceAudioPath != null || sourceAudioUri != null
        if (!hasVideoSource || (sourcePair == null && !hasAudioSource)) {
            shareAfterConversion = false
            status = "請先選擇一部影片。"
            return
        }

        val sourceBytes = sourcePair?.sourceSizeBytes ?: run {
            (sourceVideoUri?.let { queryUriSize(context, it) } ?: 0L) +
                (sourceAudioUri?.let { queryUriSize(context, it) } ?: 0L)
        }

        // Only the Share route stores the complete output in RAM and is subject to
        // the RAM output limits. Export writes directly to the user-selected SAF URI.
        if (!isExport && sourceBytes > RamOutputStore.MAX_BYTES) {
            shareAfterConversion = false
            status = "這組來源約 ${formatBytes(sourceBytes)}，超過純 RAM 分享模式的 ${formatBytes(RamOutputStore.MAX_BYTES)} 上限。請改用匯出，直接寫入所選位置。"
            return
        }
        if (!isExport && sourceBytes > RAM_WARNING_BYTES && !allowLarge) {
            pendingLargeConversion = PendingConversion(sourcePair, sourceBytes)
            return
        }

        converting = true
        if (!isExport) {
            outputReady = false
            outputSourceKey = null
            outputSizeBytes = 0L
        }
        val sessionId = if (isExport) null else RamOutputStore.createSession().also {
            outputSessionId = it
        }
        status = if (isExport) "正在建立匯出串流…" else "正在建立來源串流…"
        scope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val skipPair = if (sourceVideoPath != null) {
                        val knownVideo = sourcePair?.videoSkipBytes
                        val knownAudio = sourcePair?.audioSkipBytes
                        if (knownVideo != null && (!hasAudioSource || knownAudio != null)) {
                            knownVideo to knownAudio
                        } else {
                            detectRootM4sPrefixSkips(sourceVideoPath, sourceAudioPath)
                        }
                    } else {
                        val vSkip = sourcePair?.videoSkipBytes
                            ?: sourceVideoUri?.let { detectM4sPrefixSkip(context, it) } ?: 0
                        val aSkip = if (hasAudioSource) {
                            sourcePair?.audioSkipBytes
                                ?: sourceAudioUri?.let { detectM4sPrefixSkip(context, it) } ?: 0
                        } else null
                        vSkip to aSkip
                    }
                    val preparedVideo = prepareFfmpegInput(
                        context, sourceVideoPath, sourceVideoUri, skipPair.first, "video"
                    )
                    try {
                        val preparedAudio = if (hasAudioSource) {
                            prepareFfmpegInput(
                                context, sourceAudioPath, sourceAudioUri, skipPair.second ?: 0, "audio"
                            )
                        } else {
                            null
                        }
                        try {
                            val outputUrl = if (exportUri != null) {
                                FFmpegKitConfig.getSafParameter(context, exportUri, "rw")
                            } else {
                                FFmpegKitConfig.getSafParameter(
                                    context,
                                    RamMediaProvider.contentUri(context, requireNotNull(sessionId)),
                                    "rw"
                                )
                            }
                            check(outputUrl.isNotBlank()) {
                                if (isExport) "無法開啟選擇的匯出位置。" else "無法建立 RAM 輸出串流。"
                            }
                            PreparedConversion(preparedVideo, preparedAudio, outputUrl)
                        } catch (error: Throwable) {
                            preparedAudio?.let(::cleanupPreparedInput)
                            throw error
                        }
                    } catch (error: Throwable) {
                        cleanupPreparedInput(preparedVideo)
                        throw error
                    }
                }
            }

            if (prepared.isFailure) {
                converting = false
                shareAfterConversion = false
                sessionId?.let {
                    RamOutputStore.requestReleaseAllForSession(it)
                    if (outputSessionId == it) outputSessionId = null
                }
                status = if (isExport) {
                    "匯出準備失敗：${prepared.exceptionOrNull()?.message ?: "未知錯誤"}"
                } else {
                    "準備串流失敗：${prepared.exceptionOrNull()?.message ?: "未知錯誤"}"
                }
                return@launch
            }

            val streams = prepared.getOrThrow()
            val command = buildString {
                append("-y ")
                append("-i ${shellQuote(streams.video.url)} ")
                if (streams.audio != null) {
                    append("-i ${shellQuote(streams.audio.url)} ")
                }
                append("-map 0:v:0 ")
                if (streams.audio != null) {
                    append("-map 1:a:0 ")
                }
                append("-c copy -movflags +faststart ")
                append(shellQuote(streams.outputUrl))
            }

            status = if (isExport) {
                "正在無損合併並直接匯出到所選位置…"
            } else {
                "正在無損合併，輸出只寫入 RAM…"
            }
            FFmpegKit.executeAsync(command) { session ->
                val success = ReturnCode.isSuccess(session.returnCode)
                cleanupPreparedInput(streams.video)
                streams.audio?.let(::cleanupPreparedInput)
                scope.launch {
                    converting = false
                    val resultSize = if (sessionId != null) {
                        runCatching { RamOutputStore.size(sessionId) }.getOrDefault(0L)
                    } else {
                        exportUri?.let { queryUriSize(context, it) } ?: 0L
                    }
                    if (success && (isExport || resultSize > 0L)) {
                        if (isExport) {
                            shareAfterConversion = false
                            status = if (resultSize > 0L) {
                                "已匯出：${formatBytes(resultSize)}。"
                            } else {
                                "已完成匯出。"
                            }
                        } else {
                            outputReady = true
                            outputSourceKey = sourcePair?.stableKey ?: "incoming:${sourceVideoUri}|${sourceAudioUri}"
                            outputSizeBytes = resultSize
                            outputName = "${sourcePair?.title?.let(::safeFileName) ?: "converted_video"}.mp4"
                            RamOutputStore.setDisplayName(requireNotNull(sessionId), outputName)
                            status = "轉換完成：${formatBytes(resultSize)}。目前只存在 RAM，可直接分享。"
                            if (shareAfterConversion) {
                                shareAfterConversion = false
                                shareOutput()
                            }
                        }
                    } else {
                        shareAfterConversion = false
                        sessionId?.let {
                            RamOutputStore.requestReleaseAllForSession(it)
                            if (outputSessionId == it) outputSessionId = null
                        }
                        val log = session.allLogsAsString.orEmpty()
                        val noSpace = log.contains("No space left", ignoreCase = true) ||
                            log.contains("ENOSPC", ignoreCase = true)
                        status = when {
                            isExport && noSpace ->
                                "匯出失敗：目的地儲存空間不足。"
                            isExport ->
                                "匯出失敗：文件提供者可能不支援 MP4 所需的隨機寫入，或來源格式有問題。\n${log.takeLast(1400)}"
                            noSpace ->
                                "RAM 輸出容量不足（單一影片上限 ${formatBytes(RamOutputStore.MAX_BYTES)}，所有保留輸出合計上限 ${formatBytes(RamOutputStore.MAX_TOTAL_BYTES)}）。已中止這次轉換。"
                            else ->
                                "FFmpeg 合併失敗。請檢查來源檔案及容器格式。\n${log.takeLast(1400)}"
                        }
                    }
                }
            }
        }
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { uri ->
        val pairToExport = pendingExportPair
        pendingExportPair = null
        if (uri != null) {
            startConversion(pairToExport, exportUri = uri)
        }
    }
    val activeSourceKey = selected?.stableKey
        ?: if (videoUri != null && audioUri != null) "incoming:${videoUri}|${audioUri}" else null
    val currentOutputReady = outputReady && activeSourceKey != null && outputSourceKey == activeSourceKey

    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { settingsOpen = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "設定")
                        }
                    },
                    title = {
                        TextButton(
                            onClick = { memoryDialogOpen = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Column(horizontalAlignment = Alignment.Start) {
                                Text(
                                    "RAM ${if (memorySnapshot.processPssBytes > 0L) formatBytes(memorySnapshot.processPssBytes) else "…"}",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1
                                )
                                Text(
                                    "影片 ${formatBytes(memorySnapshot.outputAllocatedBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = {
                                pendingExportPair = selected
                                val fileName = selected?.title?.let(::safeFileName)
                                    ?: "converted_video"
                                exportPicker.launch("$fileName.mp4")
                            },
                            enabled = !scanning && !converting &&
                                (selected != null || (videoUri != null && audioUri != null))
                        ) {
                            Text("匯出")
                        }
                        IconButton(
                            onClick = { scanSavedSource() },
                            enabled = !scanning && !converting
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "重新整理影片")
                        }
                        Button(
                            onClick = {
                                if (currentOutputReady) shareOutput()
                                else startConversion(selected)
                            },
                            enabled = !scanning && !converting && (
                                currentOutputReady || selected != null || (videoUri != null && audioUri != null)
                            ),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("分享")
                        }
                    }
                )
            }
        ) { padding ->
            LazyColumn(
                state = listState,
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
                        Text(
                            status.ifBlank { "目前沒有可合併的影片。" },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (pairs.isNotEmpty()) {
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
                                    refreshToken = scanGeneration,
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
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            pair.title,
                                            modifier = Modifier.weight(1f),
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (pair.isDuplicate) {
                                            Icon(
                                                imageVector = Icons.Filled.ContentCopy,
                                                contentDescription = "重複下載",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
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
                                    enabled = !converting,
                                    onClick = {
                                        if (selected?.stableKey != pair.stableKey) status = ""
                                        selected = pair
                                    }
                                )
                            }
                        }
                    }
                }

                if (converting) {
                    item(key = "conversion-progress") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                status.ifBlank { "正在合併影片…" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                }

                if (currentOutputReady) {
                    item(key = "conversion-output") {
                        Card {
                            Column(
                                Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    "已完成合併",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "$outputName · RAM 暫存 · ${formatBytes(outputSizeBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (status.startsWith("已匯出") || status.startsWith("匯出失敗")) {
                                    Text(status, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }

                if (pairs.isNotEmpty() && !scanning && !converting && !currentOutputReady && status.isNotBlank()) {
                    item(key = "scan-or-error-status") {
                        Text(
                            status,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (memoryDialogOpen) {
            AlertDialog(
                onDismissRequest = { memoryDialogOpen = false },
                title = { Text("RAM / 記憶體監控") },
                text = {
                    Column(
                        modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        MemoryMetric("App 實際佔用（PSS）", formatBytes(memorySnapshot.processPssBytes))
                        MemoryMetric(
                            "Java Heap",
                            "${formatBytes(memorySnapshot.javaHeapUsedBytes)} / ${formatBytes(memorySnapshot.javaHeapMaxBytes)}"
                        )
                        Divider()
                        MemoryMetric("影片 RAM（實際配置）", formatBytes(memorySnapshot.outputAllocatedBytes))
                        MemoryMetric("影片資料邏輯大小", formatBytes(memorySnapshot.outputLogicalBytes))
                        MemoryMetric("保留中的輸出 Session", "${memorySnapshot.outputSessions} 個")
                        MemoryMetric("目前開啟的讀取連線", "${memorySnapshot.activeReaders} 個")
                        MemoryMetric("所有開啟中的檔案描述子", "${memorySnapshot.openDescriptors} 個")
                        MemoryMetric("等待連線關閉後釋放", formatBytes(memorySnapshot.deferredReleaseBytes))
                        MemoryMetric("縮圖 Bitmap 快取", formatBytes(memorySnapshot.thumbnailCacheBytes))
                        Divider()
                        Text(
                            "「釋放影片 RAM」會封鎖這些輸出 URI 的新讀取。已經開啟的分享／上傳連線仍可讀到結束，最後一個連線關閉後才會清掉對應 buffer。若接收 App 還沒開啟檔案就先手動釋放，它之後便無法再讀取。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (memorySnapshot.deferredReleaseSessions > 0) {
                            Text(
                                "目前有 ${memorySnapshot.deferredReleaseSessions} 個 Session 正等待讀取連線結束，約 ${formatBytes(memorySnapshot.deferredReleaseBytes)} 尚未回收。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { memoryDialogOpen = false }) { Text("關閉") }
                },
                dismissButton = {
                    TextButton(
                        enabled = !converting && memorySnapshot.outputSessions > 0,
                        onClick = {
                            val released = RamOutputStore.requestReleaseAll()
                            outputSessionId = null
                            outputReady = false
                            outputSourceKey = null
                            outputSizeBytes = 0L
                            status = if (released.openDescriptors > 0) {
                                "已要求釋放影片 RAM；仍有 ${released.activeReaders} 個讀取連線，會在它們關閉後自動回收。"
                            } else {
                                "影片 RAM 已釋放。"
                            }
                            memorySnapshot = sampleMemorySnapshot(
                                includePss = false,
                                fallbackPssBytes = memorySnapshot.processPssBytes
                            )
                            scope.launch {
                                memorySnapshot = withContext(Dispatchers.Default) {
                                    sampleMemorySnapshot(includePss = true)
                                }
                            }
                        }
                    ) {
                        Text("釋放影片 RAM")
                    }
                }
            )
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
                                    "自動掃描 PiliPlus / PiliNara 預設下載路徑",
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
                                    if (scanFolderUri == null) "選擇 PiliPlus / PiliNara 下載資料夾"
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

        if (pendingLargeConversion != null) {
            val pending = pendingLargeConversion
            AlertDialog(
                onDismissRequest = {
                    pendingLargeConversion = null
                    shareAfterConversion = false
                },
                title = { Text("大型影片 RAM 警告") },
                text = {
                    Text(
                        "來源檔案合計約 ${formatBytes(pending?.sourceBytes ?: 0L)}。單一輸出上限為 ${formatBytes(RamOutputStore.MAX_BYTES)}，所有保留中的 RAM 輸出合計上限為 ${formatBytes(RamOutputStore.MAX_TOTAL_BYTES)}；超過就會中止，不會偷偷改寫到磁碟。"
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val request = pendingLargeConversion
                        pendingLargeConversion = null
                        if (request != null) startConversion(request.pair, allowLarge = true)
                        else shareAfterConversion = false
                    }) { Text("仍要轉換") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        pendingLargeConversion = null
                        shareAfterConversion = false
                    }) { Text("取消") }
                }
            )
        }
    }
}

@Composable
private fun MemoryMetric(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun MediaThumbnail(
    pair: MediaPair,
    refreshToken: Int,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cacheKey = pair.coverCacheKey
    val cachedBitmap = remember(cacheKey) {
        cacheKey?.let { ThumbnailMemoryCache.get(it)?.asImageBitmap() }
    }
    var bitmap by remember(cacheKey) { mutableStateOf(cachedBitmap) }
    val wasInitiallyCached = remember(cacheKey) { cachedBitmap != null }

    LaunchedEffect(cacheKey, refreshToken) {
        if (cacheKey == null || bitmap != null) return@LaunchedEffect
        ThumbnailMemoryCache.get(cacheKey)?.let {
            bitmap = it.asImageBitmap()
            return@LaunchedEffect
        }
        val loaded = ThumbnailLoader.loadVisible(context, pair)
        if (loaded != null) {
            bitmap = loaded.asImageBitmap()
        }
    }

    val imageAlpha by animateFloatAsState(
        targetValue = if (bitmap != null) 1f else 0f,
        animationSpec = if (wasInitiallyCached) snap() else tween(durationMillis = 120),
        label = "thumbnail-fade"
    )

    Box(modifier, contentAlignment = Alignment.Center) {
        val loaded = bitmap
        if (loaded == null || imageAlpha < 1f) {
            Icon(
                Icons.Default.VideoFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = "影片縮圖",
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = imageAlpha },
                contentScale = ContentScale.Crop
            )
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

private fun queryUriSize(context: Context, uri: Uri): Long {
    val size = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else -1L
            } else -1L
        } ?: -1L
    }.getOrDefault(-1L)
    return size.takeIf { it >= 0L } ?: 0L
}

/**
 * SAF content:// inputs go straight to FFmpegKit's SAF protocol. Root-only files and
 * sources needing the 9-byte M4S prefix removed are streamed through a named FIFO.
 * The FIFO is only a kernel pipe: media bytes are never copied into a normal file.
 */
private fun prepareFfmpegInput(
    context: Context,
    sourcePath: String?,
    sourceUri: Uri?,
    skipBytes: Int,
    label: String
): PreparedInput {
    if (sourcePath != null) {
        val pipe = FFmpegKitConfig.registerNewFFmpegPipe(context)
            ?: error("無法建立 $label 輸入管線")
        val readerCommand = if (skipBytes > 0) {
            "tail -c +${skipBytes + 1} -- ${shellQuote(sourcePath)}"
        } else {
            "cat -- ${shellQuote(sourcePath)}"
        }
        val process = try {
            ProcessBuilder("su", "-c", "$readerCommand > ${shellQuote(pipe)} 2>/dev/null")
                .redirectErrorStream(true)
                .start()
        } catch (error: Throwable) {
            FFmpegKitConfig.closeFFmpegPipe(pipe)
            throw error
        }
        val drainThread = Thread {
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (input.read(buffer) >= 0) Unit
                }
                process.waitFor()
            }
        }.apply {
            name = "root-${label}-pipe"
            isDaemon = true
            start()
        }
        return PreparedInput(pipe, pipePath = pipe, rootProcess = process, writerThread = drainThread)
    }

    val uri = requireNotNull(sourceUri) { "缺少 $label 來源" }
    if (skipBytes <= 0) {
        val safUrl = FFmpegKitConfig.getSafParameterForRead(context, uri)
        check(safUrl.isNotBlank()) { "無法開啟 $label SAF 來源" }
        return PreparedInput(safUrl)
    }

    val pipe = FFmpegKitConfig.registerNewFFmpegPipe(context)
        ?: error("無法建立 $label 輸入管線")
    val writer = Thread {
        runCatching {
            val input = context.contentResolver.openInputStream(uri)
                ?: error("無法開啟 $label 來源")
            input.use { source ->
                skipFully(source, skipBytes)
                FileOutputStream(pipe).use { destination -> source.copyTo(destination) }
            }
        }
    }.apply {
        name = "saf-$label-pipe"
        isDaemon = true
        start()
    }
    return PreparedInput(pipe, pipePath = pipe, writerThread = writer)
}

private fun skipFully(input: InputStream, byteCount: Int) {
    var remaining = byteCount.toLong()
    while (remaining > 0L) {
        val skipped = input.skip(remaining)
        if (skipped > 0L) {
            remaining -= skipped
        } else {
            if (input.read() < 0) error("來源檔案短於預期標頭")
            remaining--
        }
    }
}

private fun cleanupPreparedInput(input: PreparedInput) {
    input.rootProcess?.let { process ->
        runCatching {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }
    }
    input.writerThread?.let { thread ->
        if (thread.isAlive) thread.interrupt()
    }
    input.pipePath?.let { FFmpegKitConfig.closeFFmpegPipe(it) }
}

private fun safeFileName(value: String): String {
    val cleaned = value.replace(Regex("[\\\\/:*?\\\"<>|]"), "_")
        .trim()
        .take(80)
    return cleaned.ifBlank { "converted_video" }
}

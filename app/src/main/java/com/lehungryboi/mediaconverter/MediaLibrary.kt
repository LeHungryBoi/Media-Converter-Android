package com.lehungryboi.mediaconverter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal val PILIPLUS_DOWNLOAD_DIRS = listOf(
    "/storage/emulated/0/Android/data/com.example.piliplus/files/download",
    "/storage/emulated/0/Android/data/com.example.pilinara/files/download"
)

private const val MAX_JSON_BYTES = 2 * 1024 * 1024
private const val MAX_COVER_BYTES = 20 * 1024 * 1024
private const val JSON_BATCH_SIZE = 50
private const val ROOT_VISIBLE_BATCH_SIZE = 8
private const val ROOT_PREFETCH_BATCH_SIZE = 6
private const val PREFETCH_AHEAD_COUNT = 10
private const val PREFETCH_BEHIND_COUNT = 4
private const val THUMB_TARGET_WIDTH = 360
private const val THUMB_TARGET_HEIGHT = 240
private const val M4S_HEADER_PROBE_BYTES = 17

private val VIDEO_DIR_REGEX = Regex("\\d{10,20}")
private val QUALITY_DIR_REGEX = Regex("\\d+")
private val M4S_BOX_TYPES = setOf("ftyp", "styp", "moof", "sidx", "free")

internal data class MediaPair(
    val title: String,
    val baseDetail: String,
    val detail: String,
    val videoUri: Uri? = null,
    val audioUri: Uri? = null,
    val videoPath: String? = null,
    val audioPath: String? = null,
    val coverPath: String? = null,
    val coverUri: Uri? = null,
    val coverUrl: String? = null,
    val coverFingerprint: String? = null,
    val metadataFingerprint: String? = null,
    val mediaFingerprint: String? = null,
    val sourceSizeBytes: Long = 0L,
    val videoSkipBytes: Int? = null,
    val audioSkipBytes: Int? = null,
    val createdAtMillis: Long = 0L,
    val isDuplicate: Boolean = false
) {
    val stableKey: String
        get() = videoPath ?: videoUri?.toString() ?: "$title|$detail"

    val coverCacheKey: String?
        get() = when {
            coverPath != null -> "root:$coverPath:${coverFingerprint.orEmpty()}"
            coverUri != null -> "uri:$coverUri:${coverFingerprint.orEmpty()}"
            !coverUrl.isNullOrBlank() -> "url:$coverUrl"
            else -> null
        }

    val usesRootCover: Boolean
        get() = coverPath != null
}

internal data class MediaPresentation(
    val title: String,
    val detail: String,
    val coverUrl: String?
)

/**
 * Pure in-memory thumbnail cache sized dynamically between 16 MiB and 32 MiB.
 * Allocates lazily as thumbnails decode (~3 MiB for 20 videos, ~32 MiB for ~200 videos).
 */
internal object ThumbnailMemoryCache {
    private val maxCacheKb: Int = run {
        val maxHeapKb = (Runtime.getRuntime().maxMemory() / 1024L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        (maxHeapKb / 8).coerceIn(16 * 1024, 32 * 1024)
    }

    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }

    fun cacheBytes(): Long = cache.size().toLong() * 1024L

    fun hasBackgroundPrefetchHeadroom(): Boolean =
        cache.size() < (cache.maxSize() * 4) / 5
}

private enum class ThumbnailPriority(val rank: Int) {
    VISIBLE(0),
    NEAR_PREFETCH(1)
}

/**
 * Viewport-first, deduplicated, strictly in-memory thumbnail loader.
 * Root covers are read in small raw-binary batches through [RootShell]; SAF and remote
 * covers load with bounded concurrency on Dispatchers.IO.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object ThumbnailLoader {
    private class PendingEntry(
        val key: String,
        val pair: MediaPair,
        var priority: ThumbnailPriority,
        var order: Long,
        val deferred: CompletableDeferred<Bitmap?> = CompletableDeferred(),
        var started: Boolean = false,
        var visibleWaiters: Int = 0
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(3)
    private val stateLock = Any()
    private val entries = LinkedHashMap<String, PendingEntry>()
    private val failedKeys = HashSet<String>()
    private var rootBackgroundQueue: List<MediaPair> = emptyList()
    private var ioBackgroundQueue: List<MediaPair> = emptyList()
    private var nextOrder = 0L
    private var appContext: Context? = null

    private val rootWake = Channel<Unit>(Channel.CONFLATED)
    private val ioWake = Channel<Unit>(Channel.CONFLATED)
    private var workersStarted = false

    private fun ensureInitialized(context: Context) {
        synchronized(stateLock) {
            if (appContext == null) appContext = context.applicationContext
            if (workersStarted) return
            workersStarted = true
        }
        scope.launch { runRootWorker() }
        repeat(3) {
            scope.launch(ioDispatcher) { runIoWorker() }
        }
    }

    suspend fun loadVisible(context: Context, pair: MediaPair): Bitmap? {
        val key = pair.coverCacheKey ?: return null
        ThumbnailMemoryCache.get(key)?.let { return it }
        ensureInitialized(context)

        val entry: PendingEntry
        var shouldWakeRoot = false
        var shouldWakeIo = false
        synchronized(stateLock) {
            ThumbnailMemoryCache.get(key)?.let { return it }
            if (key in failedKeys) return null
            val existing = entries[key]
            if (existing != null) {
                existing.visibleWaiters++
                if (!existing.started && existing.priority != ThumbnailPriority.VISIBLE) {
                    existing.priority = ThumbnailPriority.VISIBLE
                    existing.order = nextOrder++
                    if (existing.pair.usesRootCover) shouldWakeRoot = true else shouldWakeIo = true
                }
                entry = existing
            } else {
                val created = PendingEntry(
                    key = key,
                    pair = pair,
                    priority = ThumbnailPriority.VISIBLE,
                    order = nextOrder++,
                    visibleWaiters = 1
                )
                entries[key] = created
                entry = created
                if (pair.usesRootCover) shouldWakeRoot = true else shouldWakeIo = true
            }
        }
        if (shouldWakeRoot) rootWake.trySend(Unit)
        if (shouldWakeIo) ioWake.trySend(Unit)

        return try {
            entry.deferred.await()
        } finally {
            synchronized(stateLock) {
                entry.visibleWaiters = (entry.visibleWaiters - 1).coerceAtLeast(0)
                if (!entry.started && entry.visibleWaiters == 0 && entry.priority == ThumbnailPriority.VISIBLE) {
                    entries.remove(key)
                    entry.deferred.complete(null)
                }
            }
        }
    }

    fun updatePrefetchWindow(
        context: Context,
        pairs: List<MediaPair>,
        firstVisibleIndex: Int,
        lastVisibleIndex: Int
    ) {
        if (pairs.isEmpty()) {
            cancelPrefetch()
            return
        }
        ensureInitialized(context)

        val safeFirst = firstVisibleIndex.coerceIn(0, pairs.lastIndex)
        val safeLast = lastVisibleIndex.coerceIn(safeFirst, pairs.lastIndex)

        val nearIndices = buildList {
            for (i in (safeLast + 1)..minOf(pairs.lastIndex, safeLast + PREFETCH_AHEAD_COUNT)) add(i)
            for (i in (safeFirst - 1) downTo maxOf(0, safeFirst - PREFETCH_BEHIND_COUNT)) add(i)
        }
        val nearKeySet = HashSet<String>(nearIndices.size)
        val nearPairs = nearIndices.mapNotNull { index ->
            val pair = pairs[index]
            val key = pair.coverCacheKey ?: return@mapNotNull null
            nearKeySet.add(key)
            key to pair
        }

        val rootBg = ArrayList<MediaPair>()
        val ioBg = ArrayList<MediaPair>()
        val windowStart = maxOf(0, safeFirst - PREFETCH_BEHIND_COUNT)
        val windowEnd = minOf(pairs.lastIndex, safeLast + PREFETCH_AHEAD_COUNT)

        fun collectBackground(range: IntProgression) {
            for (i in range) {
                val pair = pairs[i]
                val key = pair.coverCacheKey ?: continue
                if (ThumbnailMemoryCache.get(key) != null) continue
                if (pair.usesRootCover) rootBg.add(pair) else ioBg.add(pair)
            }
        }
        if (windowEnd + 1 <= pairs.lastIndex) collectBackground((windowEnd + 1)..pairs.lastIndex)
        if (windowStart - 1 >= 0) collectBackground(0 until windowStart)

        var wakeRoot = false
        var wakeIo = false
        synchronized(stateLock) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val (key, entry) = iterator.next()
                if (!entry.started && entry.priority == ThumbnailPriority.NEAR_PREFETCH && key !in nearKeySet) {
                    iterator.remove()
                    entry.deferred.complete(null)
                }
            }

            for ((key, pair) in nearPairs) {
                if (ThumbnailMemoryCache.get(key) != null || key in failedKeys) continue
                if (entries.containsKey(key)) continue
                entries[key] = PendingEntry(
                    key = key,
                    pair = pair,
                    priority = ThumbnailPriority.NEAR_PREFETCH,
                    order = nextOrder++
                )
                if (pair.usesRootCover) wakeRoot = true else wakeIo = true
            }

            rootBackgroundQueue = rootBg.filter { it.coverCacheKey !in failedKeys }
            ioBackgroundQueue = ioBg.filter { it.coverCacheKey !in failedKeys }
            if (rootBackgroundQueue.isNotEmpty() && ThumbnailMemoryCache.hasBackgroundPrefetchHeadroom()) {
                wakeRoot = true
            }
            if (ioBackgroundQueue.isNotEmpty() && ThumbnailMemoryCache.hasBackgroundPrefetchHeadroom()) {
                wakeIo = true
            }
        }

        if (wakeRoot) rootWake.trySend(Unit)
        if (wakeIo) ioWake.trySend(Unit)
    }

    fun cancelPrefetch(clearFailures: Boolean = false) {
        synchronized(stateLock) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (!entry.started && entry.priority == ThumbnailPriority.NEAR_PREFETCH) {
                    iterator.remove()
                    entry.deferred.complete(null)
                }
            }
            rootBackgroundQueue = emptyList()
            ioBackgroundQueue = emptyList()
            if (clearFailures) failedKeys.clear()
        }
    }

    private suspend fun runRootWorker() {
        while (true) {
            rootWake.receive()
            while (true) {
                val singleVisible = synchronized(stateLock) {
                    entries.values.count { !it.started && it.pair.usesRootCover && it.priority == ThumbnailPriority.VISIBLE } == 1
                }
                if (singleVisible) {
                    // Briefly coalesce sibling visible items composing in the same frame into one shell call.
                    delay(4)
                }

                val batch = takeNextRootBatch()
                if (batch.isEmpty()) break

                val paths = batch.mapNotNull { it.pair.coverPath }
                val rawList = runCatching {
                    RootShell.readFiles(paths, MAX_COVER_BYTES, RootShell.TIMEOUT_COVERS_MS)
                }.getOrNull()

                if (rawList == null) {
                    batch.forEach { entry ->
                        if (!tryScheduleRemoteFallback(entry)) {
                            finishEntry(entry, bitmap = null, markFailed = false)
                        }
                    }
                    // Stop draining background queue after a shell error/timeout; visible loads still wake us.
                    break
                }

                batch.forEachIndexed { index, entry ->
                    val rawBytes = rawList.getOrNull(index)
                    val bitmap = if (rawBytes != null) {
                        withContext(Dispatchers.Default) {
                            runCatching { decodeSampledBitmapFromBytes(rawBytes) }.getOrNull()
                        }
                    } else {
                        null
                    }
                    if (bitmap != null) {
                        finishEntry(entry, bitmap = bitmap, markFailed = false)
                    } else if (!tryScheduleRemoteFallback(entry)) {
                        finishEntry(entry, bitmap = null, markFailed = true)
                    }
                }
            }
        }
    }

    private suspend fun runIoWorker() {
        while (true) {
            ioWake.receive()
            while (true) {
                val entry = takeNextIoEntry() ?: break
                val context = synchronized(stateLock) { appContext } ?: break
                val bitmap = loadNonRootBitmap(context, entry.pair)
                finishEntry(entry, bitmap = bitmap, markFailed = bitmap == null)
            }
        }
    }

    private fun tryScheduleRemoteFallback(entry: PendingEntry): Boolean {
        val url = entry.pair.coverUrl
        if (url.isNullOrBlank()) return false
        scope.launch(ioDispatcher) {
            val bitmap = runCatching {
                downloadThumbnailToMemory(url)?.let { bytes ->
                    withContext(Dispatchers.Default) { decodeSampledBitmapFromBytes(bytes) }
                }
            }.getOrNull()
            finishEntry(entry, bitmap = bitmap, markFailed = bitmap == null)
        }
        return true
    }

    private fun takeNextRootBatch(): List<PendingEntry> = synchronized(stateLock) {
        val visible = entries.values
            .filter { !it.started && it.pair.usesRootCover && it.priority == ThumbnailPriority.VISIBLE }
            .sortedBy { it.order }
            .take(ROOT_VISIBLE_BATCH_SIZE)
        if (visible.isNotEmpty()) {
            visible.forEach { it.started = true }
            return@synchronized visible
        }

        val near = entries.values
            .filter { !it.started && it.pair.usesRootCover && it.priority == ThumbnailPriority.NEAR_PREFETCH }
            .sortedBy { it.order }
            .take(ROOT_PREFETCH_BATCH_SIZE)
        if (near.isNotEmpty()) {
            near.forEach { it.started = true }
            return@synchronized near
        }

        if (!ThumbnailMemoryCache.hasBackgroundPrefetchHeadroom() || rootBackgroundQueue.isEmpty()) {
            rootBackgroundQueue = emptyList()
            return@synchronized emptyList()
        }

        val picked = ArrayList<PendingEntry>(ROOT_PREFETCH_BATCH_SIZE)
        var cursor = 0
        while (cursor < rootBackgroundQueue.size && picked.size < ROOT_PREFETCH_BATCH_SIZE) {
            val pair = rootBackgroundQueue[cursor++]
            val key = pair.coverCacheKey ?: continue
            if (ThumbnailMemoryCache.get(key) != null || key in failedKeys || entries.containsKey(key)) {
                continue
            }
            val entry = PendingEntry(
                key = key,
                pair = pair,
                priority = ThumbnailPriority.NEAR_PREFETCH,
                order = nextOrder++,
                started = true
            )
            entries[key] = entry
            picked.add(entry)
        }
        rootBackgroundQueue = if (cursor < rootBackgroundQueue.size) {
            rootBackgroundQueue.subList(cursor, rootBackgroundQueue.size)
        } else {
            emptyList()
        }
        picked
    }

    private fun takeNextIoEntry(): PendingEntry? = synchronized(stateLock) {
        val next = entries.values
            .filter { !it.started && !it.pair.usesRootCover }
            .minWithOrNull(compareBy<PendingEntry> { it.priority.rank }.thenBy { it.order })
        if (next != null) {
            next.started = true
            return@synchronized next
        }

        if (!ThumbnailMemoryCache.hasBackgroundPrefetchHeadroom() || ioBackgroundQueue.isEmpty()) {
            ioBackgroundQueue = emptyList()
            return@synchronized null
        }

        var cursor = 0
        while (cursor < ioBackgroundQueue.size) {
            val pair = ioBackgroundQueue[cursor++]
            val key = pair.coverCacheKey ?: continue
            if (ThumbnailMemoryCache.get(key) != null || key in failedKeys || entries.containsKey(key)) {
                continue
            }
            val entry = PendingEntry(
                key = key,
                pair = pair,
                priority = ThumbnailPriority.NEAR_PREFETCH,
                order = nextOrder++,
                started = true
            )
            entries[key] = entry
            ioBackgroundQueue = if (cursor < ioBackgroundQueue.size) {
                ioBackgroundQueue.subList(cursor, ioBackgroundQueue.size)
            } else {
                emptyList()
            }
            return@synchronized entry
        }
        ioBackgroundQueue = emptyList()
        null
    }

    private fun finishEntry(entry: PendingEntry, bitmap: Bitmap?, markFailed: Boolean) {
        if (bitmap != null) {
            ThumbnailMemoryCache.put(entry.key, bitmap)
        }
        synchronized(stateLock) {
            if (entries[entry.key] === entry) {
                entries.remove(entry.key)
            }
            if (markFailed) failedKeys.add(entry.key) else if (bitmap != null) failedKeys.remove(entry.key)
        }
        entry.deferred.complete(bitmap)
    }

    private suspend fun loadNonRootBitmap(context: Context, pair: MediaPair): Bitmap? {
        val uri = pair.coverUri
        if (uri != null) {
            val local = runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                    stream.readBytes()
                }
                bytes?.let { raw ->
                    withContext(Dispatchers.Default) { decodeSampledBitmapFromBytes(raw) }
                }
            }.getOrNull()
            if (local != null) return local
        }
        val url = pair.coverUrl
        if (!url.isNullOrBlank()) {
            return runCatching {
                downloadThumbnailToMemory(url)?.let { raw ->
                    withContext(Dispatchers.Default) { decodeSampledBitmapFromBytes(raw) }
                }
            }.getOrNull()
        }
        return null
    }
}

private fun decodeSampledBitmapFromBytes(bytes: ByteArray): Bitmap? {
    if (bytes.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    while (
        bounds.outWidth / (sampleSize * 2) >= THUMB_TARGET_WIDTH &&
        bounds.outHeight / (sampleSize * 2) >= THUMB_TARGET_HEIGHT
    ) {
        sampleSize *= 2
    }

    val options = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

private fun downloadThumbnailToMemory(imageUrl: String): ByteArray? {
    val connection = URL(imageUrl).openConnection() as? HttpURLConnection ?: return null
    return try {
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.instanceFollowRedirects = true
        connection.connect()
        if (connection.responseCode !in 200..299) return null
        connection.inputStream.use { it.readBytes() }
    } finally {
        connection.disconnect()
    }
}

private data class RootFileStat(val size: Long, val birthSeconds: Long, val mtimeSeconds: Long) {
    fun fingerprint(): String = "$size:$mtimeSeconds"
}

private data class RootCandidate(
    val qualityDir: File,
    val cidDir: File,
    val videoDir: File,
    val videoPath: String,
    val audioPath: String?,
    val entryPath: String,
    val indexPath: String,
    val coverPath: String?,
    val coverFingerprint: String?,
    val metadataFingerprint: String,
    val mediaFingerprint: String,
    val hasEntry: Boolean,
    val hasIndex: Boolean,
    val totalBytes: Long,
    val createdAtMillis: Long,
    val relativeKey: String,
    val isDuplicate: Boolean = false
)

private fun relativeDownloadKey(qualityDirPath: String): String {
    for (root in PILIPLUS_DOWNLOAD_DIRS) {
        if (qualityDirPath.startsWith("$root/")) return qualityDirPath.substring(root.length + 1)
    }
    return qualityDirPath
}

/**
 * Two-stage Root scanner:
 * 1. Single shell call enumerates valid video pairs from every supported download root and batches `stat` metadata (no covers, no M4S headers).
 * 2. Only new or modified entries fetch `entry.json` and `index.json` in raw-binary batches, reusing unchanged items from memory.
 * When the same relative download exists under multiple roots (e.g. PiliPlus and PiliNara), only one entry is kept and marked as duplicate.
 */
internal fun scanPiliPlusWithRoot(existingByKey: Map<String, MediaPair>): List<MediaPair> {
    val rootsQuoted = PILIPLUS_DOWNLOAD_DIRS.joinToString(" ") { shellQuote(it) }
    val stage1Script = """
        for __mc_root in $rootsQuoted; do
          set --
          if [ ! -d "${'$'}__mc_root" ]; then
            continue
          fi
          printf 'ROOT|%s\n' "${'$'}__mc_root"
          for __mc_v in "${'$'}__mc_root"/*/*/*/video.m4s; do
            [ -f "${'$'}__mc_v" ] || continue
            __mc_q="${'$'}{__mc_v%/*}"
            __mc_a="${'$'}__mc_q/audio.m4s"
            __mc_c="${'$'}{__mc_q%/*}"
            __mc_d="${'$'}{__mc_c%/*}"
            printf 'Q|%s\n' "${'$'}__mc_q"
            set -- "${'$'}@" "${'$'}__mc_v" "${'$'}__mc_a" "${'$'}__mc_d"
            [ -f "${'$'}__mc_c/entry.json" ] && set -- "${'$'}@" "${'$'}__mc_c/entry.json"
            [ -f "${'$'}__mc_q/index.json" ] && set -- "${'$'}@" "${'$'}__mc_q/index.json"
            [ -f "${'$'}__mc_c/cover.jpg" ] && set -- "${'$'}@" "${'$'}__mc_c/cover.jpg"
            if [ "${'$'}#" -ge 180 ]; then
              stat -c 'S|%s|%W|%Y|%n' -- "${'$'}@" 2>/dev/null
              set --
            fi
          done
          [ "${'$'}#" -gt 0 ] && stat -c 'S|%s|%W|%Y|%n' -- "${'$'}@" 2>/dev/null
        done
    """.trimIndent()

    val output = RootShell.runText(stage1Script, RootShell.TIMEOUT_SCAN_MS)
    val qualityDirs = ArrayList<String>()
    val statsByPath = HashMap<String, RootFileStat>()
    var rootCount = 0

    output.lineSequence().forEach { line ->
        when {
            line.startsWith("ROOT|") -> rootCount++
            line.startsWith("Q|") -> {
                qualityDirs.add(line.substring(2))
            }
            line.startsWith("S|") -> {
                val fields = line.split('|', limit = 5)
                if (fields.size == 5) {
                    val size = fields[1].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    val birth = fields[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    val mtime = fields[3].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    statsByPath[fields[4]] = RootFileStat(size, birth, mtime)
                }
            }
        }
    }

    if (rootCount == 0) {
        error("找不到 PiliPlus / PiliNara 下載目錄：${PILIPLUS_DOWNLOAD_DIRS.joinToString("、")}")
    }
    if (qualityDirs.isEmpty()) return emptyList()

    val candidates = ArrayList<RootCandidate>(qualityDirs.size)
    val jsonPathsToRead = LinkedHashSet<String>()

    for (qPath in qualityDirs) {
        val qualityDir = File(qPath)
        val cidDir = qualityDir.parentFile ?: continue
        val videoDir = cidDir.parentFile ?: continue
        val videoPath = "$qPath/video.m4s"
        val audioPath = "$qPath/audio.m4s"
        val entryPath = "${cidDir.absolutePath}/entry.json"
        val indexPath = "$qPath/index.json"
        val rawCoverPath = "${cidDir.absolutePath}/cover.jpg"

        val videoStat = statsByPath[videoPath]
        val audioStat = statsByPath[audioPath]
        val dirStat = statsByPath[videoDir.absolutePath]
        val entryStat = statsByPath[entryPath]
        val indexStat = statsByPath[indexPath]
        val coverStat = statsByPath[rawCoverPath]?.takeIf { it.size > 0L }

        val metadataFp = "${entryStat?.fingerprint() ?: "none"}|${indexStat?.fingerprint() ?: "none"}"
        val audioBytes = audioStat?.size?.takeIf { it > 0L } ?: 0L
        val audioFp = if (audioBytes > 0L) audioStat?.fingerprint() ?: "0:0" else "0:0"
        val mediaFp = "${videoStat?.fingerprint() ?: "0:0"}|$audioFp"
        val totalBytes = (videoStat?.size ?: 0L) + audioBytes
        val chosenSeconds = dirStat?.let { it.birthSeconds.takeIf { b -> b > 0L } ?: it.mtimeSeconds } ?: 0L
        val createdAtMillis = chosenSeconds.coerceIn(0L, Long.MAX_VALUE / 1000L) * 1000L

        val candidate = RootCandidate(
            qualityDir = qualityDir,
            cidDir = cidDir,
            videoDir = videoDir,
            videoPath = videoPath,
            audioPath = if (audioBytes > 0L) audioPath else null,
            entryPath = entryPath,
            indexPath = indexPath,
            coverPath = if (coverStat != null) rawCoverPath else null,
            coverFingerprint = coverStat?.fingerprint(),
            metadataFingerprint = metadataFp,
            mediaFingerprint = mediaFp,
            hasEntry = entryStat != null && entryStat.size > 0L,
            hasIndex = indexStat != null && indexStat.size > 0L,
            totalBytes = totalBytes,
            createdAtMillis = createdAtMillis,
            relativeKey = relativeDownloadKey(qPath)
        )
        candidates.add(candidate)
    }

    val groupedByRelativeKey = LinkedHashMap<String, MutableList<RootCandidate>>()
    for (candidate in candidates) {
        groupedByRelativeKey.getOrPut(candidate.relativeKey) { ArrayList() }.add(candidate)
    }
    val chosenCandidates = ArrayList<RootCandidate>(groupedByRelativeKey.size)
    for (group in groupedByRelativeKey.values) {
        val chosen = group.firstOrNull { it.audioPath != null } ?: group.first()
        chosenCandidates.add(if (group.size > 1) chosen.copy(isDuplicate = true) else chosen)
    }

    for (candidate in chosenCandidates) {
        val existing = existingByKey[candidate.videoPath]
        if (existing == null || existing.metadataFingerprint != candidate.metadataFingerprint) {
            if (candidate.hasEntry) jsonPathsToRead.add(candidate.entryPath)
            if (candidate.hasIndex) jsonPathsToRead.add(candidate.indexPath)
        }
    }

    val jsonTextByPath = HashMap<String, String>(jsonPathsToRead.size)
    if (jsonPathsToRead.isNotEmpty()) {
        for (chunk in jsonPathsToRead.chunked(JSON_BATCH_SIZE)) {
            val bytesList = RootShell.readFiles(chunk, MAX_JSON_BYTES, RootShell.TIMEOUT_SCAN_MS)
            chunk.forEachIndexed { index, path ->
                bytesList.getOrNull(index)?.let { raw ->
                    jsonTextByPath[path] = String(raw, Charsets.UTF_8)
                }
            }
        }
    }

    val results = ArrayList<MediaPair>(chosenCandidates.size)
    for (candidate in chosenCandidates) {
        val existing = existingByKey[candidate.videoPath]
        if (existing != null && existing.metadataFingerprint == candidate.metadataFingerprint) {
            val sameMedia = existing.mediaFingerprint == candidate.mediaFingerprint
            val sameCover = existing.coverPath == candidate.coverPath &&
                existing.coverFingerprint == candidate.coverFingerprint
            if (sameMedia && sameCover &&
                existing.createdAtMillis == candidate.createdAtMillis &&
                existing.isDuplicate == candidate.isDuplicate
            ) {
                results.add(existing)
            } else {
                results.add(
                    existing.copy(
                        detail = appendFileSize(existing.baseDetail, candidate.totalBytes),
                        audioPath = candidate.audioPath,
                        coverPath = candidate.coverPath,
                        coverFingerprint = candidate.coverFingerprint,
                        mediaFingerprint = candidate.mediaFingerprint,
                        sourceSizeBytes = candidate.totalBytes,
                        videoSkipBytes = if (sameMedia) existing.videoSkipBytes else null,
                        audioSkipBytes = if (sameMedia) existing.audioSkipBytes else null,
                        createdAtMillis = candidate.createdAtMillis,
                        isDuplicate = candidate.isDuplicate
                    )
                )
            }
            continue
        }

        val presentation = parseMediaPresentation(
            entryJson = if (candidate.hasEntry) jsonTextByPath[candidate.entryPath] else null,
            indexJson = if (candidate.hasIndex) jsonTextByPath[candidate.indexPath] else null,
            fallbackTitle = candidate.videoDir.name,
            quality = candidate.qualityDir.name
        )
        results.add(
            MediaPair(
                title = presentation.title,
                baseDetail = presentation.detail,
                detail = appendFileSize(presentation.detail, candidate.totalBytes),
                videoPath = candidate.videoPath,
                audioPath = candidate.audioPath,
                coverPath = candidate.coverPath,
                coverUrl = presentation.coverUrl,
                coverFingerprint = candidate.coverFingerprint,
                metadataFingerprint = candidate.metadataFingerprint,
                mediaFingerprint = candidate.mediaFingerprint,
                sourceSizeBytes = candidate.totalBytes,
                videoSkipBytes = null,
                audioSkipBytes = null,
                createdAtMillis = candidate.createdAtMillis,
                isDuplicate = candidate.isDuplicate
            )
        )
    }

    return sortMediaPairsNewestFirst(results)
}

private data class SafChild(
    val documentId: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long
) {
    fun fingerprint(): String = "$size:$lastModified"
}

private val SAF_PROJECTION = arrayOf(
    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    DocumentsContract.Document.COLUMN_MIME_TYPE,
    DocumentsContract.Document.COLUMN_SIZE,
    DocumentsContract.Document.COLUMN_LAST_MODIFIED
)

private fun querySafChildren(
    context: Context,
    treeUri: Uri,
    parentDocumentId: String
): List<SafChild> {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
    val result = ArrayList<SafChild>()
    context.contentResolver.query(childrenUri, SAF_PROJECTION, null, null, null)?.use { cursor ->
        val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        while (cursor.moveToNext()) {
            val id = if (idIdx >= 0 && !cursor.isNull(idIdx)) cursor.getString(idIdx) else continue
            val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else ""
            val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else ""
            val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx).coerceAtLeast(0L) else 0L
            val mod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx).coerceAtLeast(0L) else 0L
            result.add(
                SafChild(
                    documentId = id,
                    name = name,
                    isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    size = size,
                    lastModified = mod
                )
            )
        }
    }
    return result
}

/**
 * SAF scanner using single-projection DocumentsContract queries per directory (instead of
 * DocumentFile.findFile / per-property Binder IPCs), reusing unchanged metadata from memory.
 */
internal fun scanPiliPlusFolder(
    context: Context,
    treeUri: Uri,
    existingByKey: Map<String, MediaPair>
): List<MediaPair> {
    val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        ?: return emptyList()
    val found = ArrayList<MediaPair>()

    for (videoDir in querySafChildren(context, treeUri, rootDocId)) {
        if (!videoDir.isDirectory || !VIDEO_DIR_REGEX.matches(videoDir.name)) continue
        for (cidDir in querySafChildren(context, treeUri, videoDir.documentId)) {
            if (!cidDir.isDirectory || !cidDir.name.startsWith("c_")) continue
            val cidChildren = querySafChildren(context, treeUri, cidDir.documentId)
            val entryChild = cidChildren.firstOrNull { !it.isDirectory && it.name == "entry.json" }
            val coverChild = cidChildren.firstOrNull { !it.isDirectory && it.name == "cover.jpg" && it.size > 0L }
            val coverUri = coverChild?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it.documentId) }
            val coverFp = coverChild?.fingerprint()
            var cachedEntryJson: String? = null
            var entryJsonLoaded = false

            for (qualityDir in cidChildren) {
                if (!qualityDir.isDirectory || !QUALITY_DIR_REGEX.matches(qualityDir.name)) continue
                val qChildren = querySafChildren(context, treeUri, qualityDir.documentId)
                val videoChild = qChildren.firstOrNull { !it.isDirectory && it.name == "video.m4s" } ?: continue
                val audioChild = qChildren.firstOrNull { !it.isDirectory && it.name == "audio.m4s" }
                    ?.takeIf { it.size > 0L }
                val indexChild = qChildren.firstOrNull { !it.isDirectory && it.name == "index.json" }

                val videoUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, videoChild.documentId)
                val audioUri = audioChild?.let {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, it.documentId)
                }
                val metadataFp = "${entryChild?.fingerprint() ?: "none"}|${indexChild?.fingerprint() ?: "none"}"
                val mediaFp = "${videoChild.fingerprint()}|${audioChild?.fingerprint() ?: "none"}"
                val sourceBytes = videoChild.size + (audioChild?.size ?: 0L)
                val createdAtMillis = videoDir.lastModified.takeIf { it > 0L }
                    ?: maxOf(videoChild.lastModified, audioChild?.lastModified ?: 0L).coerceAtLeast(0L)

                val existing = existingByKey[videoUri.toString()]
                if (existing != null && existing.metadataFingerprint == metadataFp) {
                    val sameMedia = existing.mediaFingerprint == mediaFp
                    val sameCover = existing.coverUri == coverUri && existing.coverFingerprint == coverFp
                    if (sameMedia && sameCover && existing.createdAtMillis == createdAtMillis) {
                        found.add(existing)
                    } else {
                        found.add(
                            existing.copy(
                                detail = appendFileSize(existing.baseDetail, sourceBytes),
                                audioUri = audioUri,
                                coverUri = coverUri,
                                coverFingerprint = coverFp,
                                mediaFingerprint = mediaFp,
                                sourceSizeBytes = sourceBytes,
                                videoSkipBytes = if (sameMedia) existing.videoSkipBytes else null,
                                audioSkipBytes = if (sameMedia) existing.audioSkipBytes else null,
                                createdAtMillis = createdAtMillis
                            )
                        )
                    }
                    continue
                }

                if (!entryJsonLoaded) {
                    entryJsonLoaded = true
                    cachedEntryJson = entryChild?.let {
                        readUriText(context, DocumentsContract.buildDocumentUriUsingTree(treeUri, it.documentId))
                    }
                }
                val indexJson = indexChild?.let {
                    readUriText(context, DocumentsContract.buildDocumentUriUsingTree(treeUri, it.documentId))
                }
                val presentation = parseMediaPresentation(
                    entryJson = cachedEntryJson,
                    indexJson = indexJson,
                    fallbackTitle = videoDir.name,
                    quality = qualityDir.name
                )
                found.add(
                    MediaPair(
                        title = presentation.title,
                        baseDetail = presentation.detail,
                        detail = appendFileSize(presentation.detail, sourceBytes),
                        videoUri = videoUri,
                        audioUri = audioUri,
                        coverUri = coverUri,
                        coverUrl = presentation.coverUrl,
                        coverFingerprint = coverFp,
                        metadataFingerprint = metadataFp,
                        mediaFingerprint = mediaFp,
                        sourceSizeBytes = sourceBytes,
                        videoSkipBytes = null,
                        audioSkipBytes = null,
                        createdAtMillis = createdAtMillis
                    )
                )
            }
        }
    }
    return sortMediaPairsNewestFirst(found)
}

private fun readUriText(context: Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.openInputStream(uri)
            ?.bufferedReader()
            ?.use { it.readText() }
    }.getOrNull()

internal fun detectRootM4sPrefixSkips(videoPath: String, audioPath: String?): Pair<Int, Int?> {
    val paths = buildList {
        add(videoPath)
        if (audioPath != null) add(audioPath)
    }
    val headers = RootShell.readFileHeads(
        paths = paths,
        byteCount = M4S_HEADER_PROBE_BYTES,
        timeoutMs = RootShell.TIMEOUT_QUICK_MS
    )
    val videoSkip = headers.getOrNull(0)?.let(::detectM4sPrefixSkip) ?: 0
    val audioSkip = if (audioPath != null) headers.getOrNull(1)?.let(::detectM4sPrefixSkip) ?: 0 else null
    return videoSkip to audioSkip
}

internal fun detectM4sPrefixSkip(context: Context, uri: Uri): Int {
    val prefix = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            readUpTo(input, M4S_HEADER_PROBE_BYTES)
        }
    }.getOrNull() ?: return 0
    return detectM4sPrefixSkip(prefix)
}

private fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
    val data = ByteArray(maxBytes)
    var offset = 0
    while (offset < maxBytes) {
        val count = input.read(data, offset, maxBytes - offset)
        if (count <= 0) break
        offset += count
    }
    return data.copyOf(offset)
}

internal fun detectM4sPrefixSkip(bytes: ByteArray): Int {
    if (bytes.size < M4S_HEADER_PROBE_BYTES) return 0
    val normalType = String(bytes, 4, 4, Charsets.US_ASCII)
    val shiftedType = String(bytes, 13, 4, Charsets.US_ASCII)
    return if (normalType !in M4S_BOX_TYPES && shiftedType in M4S_BOX_TYPES) 9 else 0
}

internal fun sortMediaPairsNewestFirst(items: List<MediaPair>): List<MediaPair> =
    items.sortedWith(
        compareByDescending<MediaPair> { it.createdAtMillis }
            .thenBy { it.title.lowercase(Locale.ROOT) }
            .thenBy { it.detail }
    )

internal fun parseMediaPresentation(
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

internal fun appendFileSize(detail: String, bytes: Long): String =
    if (bytes > 0L) "$detail · ${formatBytes(bytes)}" else detail

internal fun formatBytes(bytes: Long): String = if (bytes >= 1024L * 1024L) {
    String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
} else {
    String.format(Locale.US, "%.0f KB", bytes / 1024.0)
}

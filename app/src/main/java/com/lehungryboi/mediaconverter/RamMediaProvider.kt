package com.lehungryboi.mediaconverter

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.Handler
import android.os.HandlerThread
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException
import java.io.OutputStream
import java.util.UUID
import kotlin.math.min

/**
 * Exposes per-conversion, seekable RAM-backed MP4 sessions through unique content:// URIs.
 * A session is retained until it is explicitly released and every opened descriptor is closed.
 */
class RamMediaProvider : ContentProvider() {
    private lateinit var callbackThread: HandlerThread
    private lateinit var callbackHandler: Handler

    override fun onCreate(): Boolean {
        callbackThread = HandlerThread("ram-media-provider").apply { start() }
        callbackHandler = Handler(callbackThread.looper)
        return true
    }

    override fun getType(uri: Uri): String {
        sessionIdFromUri(uri)
        return "video/mp4"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val sessionId = sessionIdFromUri(uri)
        val metadata = RamOutputStore.metadata(sessionId)
            ?: throw FileNotFoundException("RAM output is no longer available")
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            val row = newRow()
            columns.forEach { column ->
                row.add(
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> metadata.displayName
                        OpenableColumns.SIZE -> metadata.size
                        else -> null
                    }
                )
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val sessionId = sessionIdFromUri(uri)
        val canRead = mode.contains('r')
        val canWrite = mode.contains('w')
        if (!canRead && !canWrite) {
            throw FileNotFoundException("Unsupported mode: $mode")
        }

        // FFmpegKit opens the output with "rw" so MP4 can seek while writing faststart metadata.
        RamOutputStore.openHandle(sessionId, isReader = canRead && !canWrite)

        val descriptorMode = when {
            canRead && canWrite -> ParcelFileDescriptor.MODE_READ_WRITE
            canWrite -> ParcelFileDescriptor.MODE_WRITE_ONLY
            else -> ParcelFileDescriptor.MODE_READ_ONLY
        }
        return try {
            val storageManager = requireNotNull(context).getSystemService(StorageManager::class.java)
            storageManager.openProxyFileDescriptor(
                descriptorMode,
                object : ProxyFileDescriptorCallback() {
                    override fun onGetSize(): Long = RamOutputStore.size(sessionId)

                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                        if (!canRead) throw ErrnoException("read", OsConstants.EBADF)
                        return RamOutputStore.readAt(sessionId, offset, data, size)
                    }

                    override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                        if (!canWrite) throw ErrnoException("write", OsConstants.EBADF)
                        return RamOutputStore.writeAt(sessionId, offset, data, size)
                    }

                    override fun onFsync() = Unit

                    override fun onRelease() {
                        RamOutputStore.closeHandle(sessionId, isReader = canRead && !canWrite)
                    }
                },
                callbackHandler
            )
        } catch (error: Throwable) {
            RamOutputStore.closeHandle(sessionId, isReader = canRead && !canWrite)
            throw error
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read/write through openFile only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use the in-app RAM release control")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Read/write through openFile only")

    private fun sessionIdFromUri(uri: Uri): String {
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "output") {
            throw FileNotFoundException("Unknown in-memory media")
        }
        val fileName = segments[1]
        if (!fileName.endsWith(".mp4")) throw FileNotFoundException("Unknown in-memory media")
        val id = fileName.removeSuffix(".mp4")
        return try {
            UUID.fromString(id).toString()
        } catch (_: IllegalArgumentException) {
            throw FileNotFoundException("Unknown in-memory media")
        }
    }

    companion object {
        fun contentUri(context: android.content.Context, sessionId: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority("${context.packageName}.rammedia")
                .appendPath("output")
                .appendPath("$sessionId.mp4")
                .build()
    }
}

internal data class RamOutputMetadata(val displayName: String, val size: Long)

internal data class RamOutputMemoryStats(
    val sessionCount: Int,
    val allocatedBytes: Long,
    val logicalBytes: Long,
    val activeReaders: Int,
    val openDescriptors: Int,
    val deferredReleaseBytes: Long,
    val deferredReleaseSessions: Int
)

/** Result after a release request; open readers keep their bytes until their descriptors close. */
internal object RamOutputStore {
    const val MAX_BYTES: Long = 128L * 1024L * 1024L
    const val MAX_TOTAL_BYTES: Long = 256L * 1024L * 1024L
    private const val PAGE_SIZE = 64 * 1024
    private val lock = Any()
    private val sessions = LinkedHashMap<String, Session>()
    private var currentSessionId: String? = null
    private var allocatedBytes = 0L

    private class Session {
        val pages = ArrayList<ByteArray?>()
        var currentSize = 0L
        var displayName = "converted_video.mp4"
        var openDescriptors = 0
        var activeReaders = 0
        var releaseRequested = false
    }

    fun createSession(): String = synchronized(lock) {
        val id = UUID.randomUUID().toString()
        sessions[id] = Session()
        currentSessionId = id
        id
    }

    fun currentSessionId(): String? = synchronized(lock) { currentSessionId }

    fun setDisplayName(sessionId: String, value: String) = synchronized(lock) {
        sessions[sessionId]?.displayName = value
    }

    fun metadata(sessionId: String): RamOutputMetadata? = synchronized(lock) {
        sessions[sessionId]?.let { RamOutputMetadata(it.displayName, it.currentSize) }
    }

    fun size(sessionId: String): Long = synchronized(lock) {
        sessions[sessionId]?.currentSize
            ?: throw FileNotFoundException("RAM output is no longer available")
    }

    fun openHandle(sessionId: String, isReader: Boolean) = synchronized(lock) {
        val session = sessions[sessionId]
            ?: throw FileNotFoundException("RAM output is no longer available")
        if (session.releaseRequested) {
            throw FileNotFoundException("RAM output has been manually released")
        }
        session.openDescriptors++
        if (isReader) session.activeReaders++
    }

    fun closeHandle(sessionId: String, isReader: Boolean) = synchronized(lock) {
        val session = sessions[sessionId] ?: return@synchronized
        session.openDescriptors = (session.openDescriptors - 1).coerceAtLeast(0)
        if (isReader) session.activeReaders = (session.activeReaders - 1).coerceAtLeast(0)
        if (session.releaseRequested && session.openDescriptors == 0) {
            removeSessionLocked(sessionId, session)
        }
    }

    fun requestReleaseAllForSession(sessionId: String): RamOutputMemoryStats = synchronized(lock) {
        val session = sessions[sessionId] ?: return@synchronized memoryStatsLocked()
        session.releaseRequested = true
        if (currentSessionId == sessionId) currentSessionId = null
        if (session.openDescriptors == 0) removeSessionLocked(sessionId, session)
        memoryStatsLocked()
    }

    fun requestReleaseAll(): RamOutputMemoryStats = synchronized(lock) {
        currentSessionId = null
        sessions.values.forEach { it.releaseRequested = true }
        sessions.toList().forEach { (id, session) ->
            if (session.openDescriptors == 0) removeSessionLocked(id, session)
        }
        memoryStatsLocked()
    }

    fun memoryStats(): RamOutputMemoryStats = synchronized(lock) { memoryStatsLocked() }

    fun readAt(sessionId: String, offset: Long, target: ByteArray, requested: Int): Int =
        synchronized(lock) {
            val session = sessions[sessionId]
                ?: throw FileNotFoundException("RAM output is no longer available")
            if (offset < 0L) throw ErrnoException("read", OsConstants.EINVAL)
            if (offset >= session.currentSize || requested <= 0) return@synchronized 0
            val count = min(requested.toLong(), session.currentSize - offset).toInt()
            var targetOffset = 0
            var position = offset
            var remaining = count
            while (remaining > 0) {
                val pageIndex = (position / PAGE_SIZE).toInt()
                val pageOffset = (position % PAGE_SIZE).toInt()
                val chunk = min(remaining, PAGE_SIZE - pageOffset)
                val page = session.pages.getOrNull(pageIndex)
                if (page == null) {
                    java.util.Arrays.fill(target, targetOffset, targetOffset + chunk, 0.toByte())
                } else {
                    System.arraycopy(page, pageOffset, target, targetOffset, chunk)
                }
                targetOffset += chunk
                position += chunk
                remaining -= chunk
            }
            count
        }

    fun writeAt(sessionId: String, offset: Long, source: ByteArray, count: Int): Int =
        synchronized(lock) {
            val session = sessions[sessionId]
                ?: throw FileNotFoundException("RAM output is no longer available")
            if (offset < 0L || count < 0 || offset > MAX_BYTES - count.toLong()) {
                throw ErrnoException("write", OsConstants.ENOSPC)
            }
            var sourceOffset = 0
            var position = offset
            var remaining = count
            while (remaining > 0) {
                val pageIndex = (position / PAGE_SIZE).toInt()
                val pageOffset = (position % PAGE_SIZE).toInt()
                while (session.pages.size <= pageIndex) session.pages.add(null)
                var page = session.pages[pageIndex]
                if (page == null) {
                    if (allocatedBytes > MAX_TOTAL_BYTES - PAGE_SIZE) {
                        throw ErrnoException("write", OsConstants.ENOSPC)
                    }
                    page = ByteArray(PAGE_SIZE)
                    session.pages[pageIndex] = page
                    allocatedBytes += PAGE_SIZE
                }
                val chunk = min(remaining, PAGE_SIZE - pageOffset)
                System.arraycopy(source, sourceOffset, page, pageOffset, chunk)
                sourceOffset += chunk
                position += chunk
                remaining -= chunk
            }
            session.currentSize = maxOf(session.currentSize, offset + count)
            count
        }

    fun copyTo(sessionId: String, output: OutputStream) {
        openHandle(sessionId, isReader = true)
        try {
            val buffer = ByteArray(PAGE_SIZE)
            var offset = 0L
            while (true) {
                val count = readAt(sessionId, offset, buffer, buffer.size)
                if (count <= 0) break
                output.write(buffer, 0, count)
                offset += count
            }
        } finally {
            closeHandle(sessionId, isReader = true)
        }
    }

    private fun memoryStatsLocked(): RamOutputMemoryStats {
        val all = sessions.values
        return RamOutputMemoryStats(
            sessionCount = sessions.size,
            allocatedBytes = allocatedBytes,
            logicalBytes = all.sumOf { it.currentSize },
            activeReaders = all.sumOf { it.activeReaders },
            openDescriptors = all.sumOf { it.openDescriptors },
            deferredReleaseBytes = all.filter { it.releaseRequested }
                .sumOf { session -> session.pages.count { it != null }.toLong() * PAGE_SIZE },
            deferredReleaseSessions = all.count { it.releaseRequested }
        )
    }

    private fun removeSessionLocked(id: String, session: Session) {
        if (sessions[id] !== session) return
        allocatedBytes -= session.pages.count { it != null }.toLong() * PAGE_SIZE
        session.pages.clear()
        sessions.remove(id)
        if (currentSessionId == id) currentSessionId = null
    }
}

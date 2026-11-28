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
import java.io.OutputStream
import kotlin.math.min

/**
 * Exposes the current converted MP4 as a seekable, RAM-backed content:// document.
 * It deliberately does not create a media file in app storage.
 */
class RamMediaProvider : ContentProvider() {
    private lateinit var callbackThread: HandlerThread
    private lateinit var callbackHandler: Handler

    override fun onCreate(): Boolean {
        callbackThread = HandlerThread("ram-media-provider").apply { start() }
        callbackHandler = Handler(callbackThread.looper)
        return true
    }

    override fun getType(uri: Uri): String = "video/mp4"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        validateUri(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            val row = newRow()
            columns.forEach { column ->
                row.add(
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> RamOutputStore.displayName()
                        OpenableColumns.SIZE -> RamOutputStore.size()
                        else -> null
                    }
                )
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        validateUri(uri)
        val canRead = mode.contains('r')
        val canWrite = mode.contains('w')
        if (!canRead && !canWrite) {
            throw java.io.FileNotFoundException("Unsupported mode: $mode")
        }

        // FFmpegKit opens this URI with "rw" so MP4 can seek while writing faststart metadata.
        if (canWrite) RamOutputStore.reset()

        val descriptorMode = when {
            canRead && canWrite -> ParcelFileDescriptor.MODE_READ_WRITE
            canWrite -> ParcelFileDescriptor.MODE_WRITE_ONLY
            else -> ParcelFileDescriptor.MODE_READ_ONLY
        }
        val storageManager = requireNotNull(context).getSystemService(StorageManager::class.java)

        return storageManager.openProxyFileDescriptor(
            descriptorMode,
            object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long = RamOutputStore.size()

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    if (!canRead) throw ErrnoException("read", OsConstants.EBADF)
                    return RamOutputStore.readAt(offset, data, size)
                }

                override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                    if (!canWrite) throw ErrnoException("write", OsConstants.EBADF)
                    return RamOutputStore.writeAt(offset, data, size)
                }

                override fun onFsync() = Unit
                override fun onRelease() = Unit
            },
            callbackHandler
        )
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read/write through openFile only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read/write through openFile only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Read/write through openFile only")

    private fun validateUri(uri: Uri) {
        if (uri.lastPathSegment != "output.mp4") {
            throw java.io.FileNotFoundException("Unknown in-memory media")
        }
    }

    companion object {
        fun contentUri(context: android.content.Context): Uri =
            Uri.Builder()
                .scheme("content")
                .authority("${context.packageName}.rammedia")
                .appendPath("output.mp4")
                .build()
    }
}

/**
 * Sparse, paged byte store. Only touched 64 KiB pages are allocated, and output is
 * hard-limited so a malformed or unexpectedly large conversion cannot exhaust the heap.
 */
internal object RamOutputStore {
    const val MAX_BYTES: Long = 128L * 1024L * 1024L
    private const val PAGE_SIZE = 64 * 1024
    private val lock = Any()
    private val pages = ArrayList<ByteArray?>()
    private var currentSize = 0L
    private var currentDisplayName = "converted_video.mp4"

    fun reset() = synchronized(lock) {
        pages.clear()
        currentSize = 0L
        currentDisplayName = "converted_video.mp4"
    }

    fun setDisplayName(value: String) = synchronized(lock) {
        currentDisplayName = value
    }

    fun displayName(): String = synchronized(lock) { currentDisplayName }

    fun size(): Long = synchronized(lock) { currentSize }

    fun writeAt(offset: Long, source: ByteArray, count: Int): Int = synchronized(lock) {
        if (offset < 0L || count < 0 || offset > MAX_BYTES - count.toLong()) {
            throw ErrnoException("write", OsConstants.ENOSPC)
        }
        var sourceOffset = 0
        var position = offset
        var remaining = count
        while (remaining > 0) {
            val pageIndex = (position / PAGE_SIZE).toInt()
            val pageOffset = (position % PAGE_SIZE).toInt()
            while (pages.size <= pageIndex) pages.add(null)
            val page = pages[pageIndex] ?: ByteArray(PAGE_SIZE).also { pages[pageIndex] = it }
            val chunk = min(remaining, PAGE_SIZE - pageOffset)
            System.arraycopy(source, sourceOffset, page, pageOffset, chunk)
            sourceOffset += chunk
            position += chunk
            remaining -= chunk
        }
        currentSize = maxOf(currentSize, offset + count)
        count
    }

    fun readAt(offset: Long, target: ByteArray, requested: Int): Int = synchronized(lock) {
        if (offset < 0L) throw ErrnoException("read", OsConstants.EINVAL)
        if (offset >= currentSize || requested <= 0) return@synchronized 0
        val count = min(requested.toLong(), currentSize - offset).toInt()
        var targetOffset = 0
        var position = offset
        var remaining = count
        while (remaining > 0) {
            val pageIndex = (position / PAGE_SIZE).toInt()
            val pageOffset = (position % PAGE_SIZE).toInt()
            val chunk = min(remaining, PAGE_SIZE - pageOffset)
            val page = pages.getOrNull(pageIndex)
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

    fun copyTo(output: OutputStream) {
        val buffer = ByteArray(PAGE_SIZE)
        var offset = 0L
        while (true) {
            val count = readAt(offset, buffer, buffer.size)
            if (count <= 0) break
            output.write(buffer, 0, count)
            offset += count
        }
    }
}

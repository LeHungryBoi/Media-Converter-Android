package com.lehungryboi.mediaconverter

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class RootAccessException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class RootTimeoutException(message: String) : IOException(message)

private class RootFramingException(message: String) : IOException(message)

/**
 * Maintains a single reusable `su` shell session with length-prefixed binary framing,
 * separate stderr draining, per-command timeouts, automatic recovery, and idle shutdown.
 */
internal object RootShell {
    const val TIMEOUT_AUTH_MS = 15_000L
    const val TIMEOUT_QUICK_MS = 5_000L
    const val TIMEOUT_COVERS_MS = 8_000L
    const val TIMEOUT_SCAN_MS = 15_000L
    private const val IDLE_CLOSE_MS = 60_000L
    private const val MAX_LINE_BYTES = 64 * 1024
    private const val MAX_TEXT_RESPONSE_BYTES = 16 * 1024 * 1024
    private const val STREAM_BUFFER_BYTES = 64 * 1024

    private val lock = ReentrantLock()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "root-shell-timer").apply { isDaemon = true }
    }

    private var activeSession: Session? = null
    private var idleCloseFuture: ScheduledFuture<*>? = null
    private var lastUsedNanos: Long = 0L

    private class Session(val process: Process) {
        val stdin: OutputStream = process.outputStream
        val stdout: BufferedInputStream = BufferedInputStream(process.inputStream, STREAM_BUFFER_BYTES)
        private val stderrLock = Any()
        private val stderrTail = StringBuilder()

        init {
            Thread({
                runCatching {
                    val buffer = ByteArray(1024)
                    process.errorStream.use { stream ->
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            val text = String(buffer, 0, count, Charsets.UTF_8)
                            synchronized(stderrLock) {
                                stderrTail.append(text)
                                if (stderrTail.length > 600) {
                                    stderrTail.delete(0, stderrTail.length - 600)
                                }
                            }
                        }
                    }
                }
            }, "root-shell-stderr").apply {
                isDaemon = true
                start()
            }
        }

        fun recentStderr(): String = synchronized(stderrLock) { stderrTail.toString().trim() }

        fun isAlive(): Boolean = process.isAlive

        fun destroy() {
            runCatching { stdin.close() }
            runCatching { stdout.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.destroyForcibly() }
        }
    }

    fun runText(script: String, timeoutMs: Long = TIMEOUT_SCAN_MS): String =
        withRetry(allowRetry = true) { session ->
            executeTextLocked(session, script, timeoutMs)
        }

    /**
     * Reads complete raw bytes for each path in [paths] in one framed shell call.
     * Missing files, empty files, or files larger than [maxBytesPerFile] yield null at their index.
     */
    fun readFiles(
        paths: List<String>,
        maxBytesPerFile: Int,
        timeoutMs: Long = TIMEOUT_COVERS_MS
    ): List<ByteArray?> {
        if (paths.isEmpty()) return emptyList()
        return withRetry(allowRetry = true) { session ->
            executeFramedReadLocked(
                session = session,
                paths = paths,
                maxBytes = maxBytesPerFile,
                truncateToMax = false,
                timeoutMs = timeoutMs
            )
        }
    }

    /**
     * Reads up to the first [byteCount] raw bytes of each path in [paths] in one framed shell call.
     */
    fun readFileHeads(
        paths: List<String>,
        byteCount: Int,
        timeoutMs: Long = TIMEOUT_QUICK_MS
    ): List<ByteArray?> {
        if (paths.isEmpty()) return emptyList()
        return withRetry(allowRetry = true) { session ->
            executeFramedReadLocked(
                session = session,
                paths = paths,
                maxBytes = byteCount,
                truncateToMax = true,
                timeoutMs = timeoutMs
            )
        }
    }

    fun close() {
        lock.withLock {
            cancelIdleCloseLocked()
            destroySessionLocked()
        }
    }

    private fun <T> withRetry(allowRetry: Boolean, block: (Session) -> T): T {
        var attempt = 0
        while (true) {
            attempt++
            lock.withLock {
                cancelIdleCloseLocked()
                val hadSession = activeSession?.isAlive() == true
                val session = try {
                    ensureSessionLocked()
                } catch (error: Throwable) {
                    destroySessionLocked()
                    throw error
                }
                try {
                    val result = block(session)
                    scheduleIdleCloseLocked()
                    return result
                } catch (error: Throwable) {
                    destroySessionLocked()
                    val shouldRetry = allowRetry &&
                        attempt == 1 &&
                        (error is RootFramingException || (error is EOFException && hadSession) || (error is IOException && hadSession && error !is RootTimeoutException && error !is RootAccessException))
                    if (!shouldRetry) {
                        if (error is RootTimeoutException) {
                            throw RootTimeoutException("Root 指令逾時，請確認 Magisk / KernelSU 授權狀態後重試。")
                        }
                        throw error
                    }
                }
            }
        }
    }

    private fun ensureSessionLocked(): Session {
        val current = activeSession
        if (current != null && current.isAlive()) return current

        destroySessionLocked()
        val process = try {
            ProcessBuilder("su")
                .redirectErrorStream(false)
                .start()
        } catch (error: IOException) {
            throw RootAccessException(
                "找不到 su 指令，請確認裝置已取得 Root 權限，或到設定改用「Android 資料夾權限」。",
                error
            )
        }

        val session = Session(process)
        activeSession = session
        val uidOutput = try {
            executeTextLocked(session, "id -u", TIMEOUT_AUTH_MS).trim()
        } catch (timeout: RootTimeoutException) {
            destroySessionLocked()
            throw RootTimeoutException("等待 Root 授權逾時，請在 Magisk / KernelSU 允許授權後重試。")
        } catch (error: Throwable) {
            val detail = session.recentStderr().ifBlank { error.message.orEmpty() }
            destroySessionLocked()
            throw RootAccessException(
                "沒有取得 Root 權限。請在 Magisk / KernelSU 的授權視窗允許 Media Converter。${if (detail.isNotBlank()) "輸出：${detail.take(300)}" else ""}",
                error
            )
        }

        if (uidOutput != "0") {
            val detail = session.recentStderr().ifBlank { uidOutput }
            destroySessionLocked()
            throw RootAccessException(
                "沒有取得 Root 權限。請在 Magisk / KernelSU 的授權視窗允許 Media Converter。輸出：${detail.take(300)}"
            )
        }
        return session
    }

    private fun executeTextLocked(session: Session, script: String, timeoutMs: Long): String {
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val beginMarker = "__MC_B_${nonce}__"
        val endMarker = "__MC_E_${nonce}__"
        val payload = buildString(script.length + 128) {
            append("printf '%s\\n' ").append(shellQuote(beginMarker)).append('\n')
            append(script)
            if (!script.endsWith('\n')) append('\n')
            append("printf '%s\\n' ").append(shellQuote(endMarker)).append('\n')
        }

        return runWithTimeout(session, timeoutMs) {
            writeAndFlush(session, payload)
            seekBeginMarker(session.stdout, beginMarker)

            val output = ByteArrayOutputStream(4096)
            var firstLine = true
            while (true) {
                val line = readRawLine(session.stdout)
                if (line.equalsAscii(endMarker)) break
                if (!firstLine) output.write('\n'.code)
                firstLine = false
                if (output.size() + line.size > MAX_TEXT_RESPONSE_BYTES) {
                    throw RootFramingException("Root 回傳資料過大")
                }
                output.write(line)
            }
            output.toString(Charsets.UTF_8.name())
        }
    }

    private fun executeFramedReadLocked(
        session: Session,
        paths: List<String>,
        maxBytes: Int,
        truncateToMax: Boolean,
        timeoutMs: Long
    ): List<ByteArray?> {
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val beginMarker = "__MC_B_${nonce}__"
        val endMarker = "__MC_E_${nonce}__"
        val payload = buildString(paths.size * 140 + 256) {
            append("printf '%s\\n' ").append(shellQuote(beginMarker)).append('\n')
            append("for __mc_f in")
            for (path in paths) {
                append(' ').append(shellQuote(path))
            }
            append("; do\n")
            append("  if [ -f \"\$__mc_f\" ]; then\n")
            append("    __mc_s=\$(stat -c %s -- \"\$__mc_f\" 2>/dev/null)\n")
            if (truncateToMax) {
                append("    if [ -n \"\$__mc_s\" ] && [ \"\$__mc_s\" -gt 0 ]; then\n")
                append("      [ \"\$__mc_s\" -gt ").append(maxBytes).append(" ] && __mc_s=").append(maxBytes).append('\n')
                append("      printf 'D %s\\n' \"\$__mc_s\"\n")
                append("      head -c \"\$__mc_s\" -- \"\$__mc_f\" 2>/dev/null\n")
                append("      printf '\\n'\n")
                append("    else\n")
                append("      printf 'M\\n'\n")
                append("    fi\n")
            } else {
                append("    if [ -n \"\$__mc_s\" ] && [ \"\$__mc_s\" -gt 0 ] && [ \"\$__mc_s\" -le ").append(maxBytes).append(" ]; then\n")
                append("      printf 'D %s\\n' \"\$__mc_s\"\n")
                append("      head -c \"\$__mc_s\" -- \"\$__mc_f\" 2>/dev/null\n")
                append("      printf '\\n'\n")
                append("    else\n")
                append("      printf 'M\\n'\n")
                append("    fi\n")
            }
            append("  else\n")
            append("    printf 'M\\n'\n")
            append("  fi\n")
            append("done\n")
            append("printf '%s\\n' ").append(shellQuote(endMarker)).append('\n')
        }

        return runWithTimeout(session, timeoutMs) {
            writeAndFlush(session, payload)
            seekBeginMarker(session.stdout, beginMarker)

            val results = ArrayList<ByteArray?>(paths.size)
            repeat(paths.size) {
                val header = String(readRawLine(session.stdout), Charsets.US_ASCII)
                when {
                    header == "M" -> results.add(null)
                    header.startsWith("D ") -> {
                        val expectedSize = header.substring(2).toIntOrNull()
                            ?: throw RootFramingException("無效的資料長度標頭：$header")
                        if (expectedSize !in 1..maxBytes) {
                            throw RootFramingException("資料長度超出上限：$expectedSize")
                        }
                        val bytes = readExactBytes(session.stdout, expectedSize)
                        val trailing = session.stdout.read()
                        if (trailing != '\n'.code) {
                            throw RootFramingException("資料結尾標記不符")
                        }
                        results.add(bytes)
                    }
                    else -> throw RootFramingException("非預期的回傳標頭：${header.take(40)}")
                }
            }

            val trailer = readRawLine(session.stdout)
            if (!trailer.equalsAscii(endMarker)) {
                throw RootFramingException("指令結束標記不符")
            }
            results
        }
    }

    private fun <T> runWithTimeout(session: Session, timeoutMs: Long, block: () -> T): T {
        val timedOut = AtomicBoolean(false)
        val watchdog = scheduler.schedule({
            timedOut.set(true)
            session.destroy()
        }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            block()
        } catch (error: Throwable) {
            if (timedOut.get()) {
                throw RootTimeoutException("Root command timed out after ${timeoutMs}ms")
            }
            throw error
        } finally {
            watchdog.cancel(false)
        }
    }

    private fun writeAndFlush(session: Session, script: String) {
        session.stdin.write(script.toByteArray(Charsets.UTF_8))
        session.stdin.flush()
    }

    private fun seekBeginMarker(input: InputStream, beginMarker: String) {
        repeat(64) {
            val line = readRawLine(input)
            if (line.equalsAscii(beginMarker)) return
        }
        throw RootFramingException("找不到指令起始標記")
    }

    private fun readRawLine(input: InputStream): ByteArray {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val value = input.read()
            if (value < 0) throw EOFException("Root shell 已意外結束")
            if (value == '\n'.code) break
            if (buffer.size() >= MAX_LINE_BYTES) {
                throw RootFramingException("回傳單行資料過長")
            }
            buffer.write(value)
        }
        val bytes = buffer.toByteArray()
        return if (bytes.isNotEmpty() && bytes[bytes.lastIndex] == '\r'.code.toByte()) {
            bytes.copyOf(bytes.size - 1)
        } else {
            bytes
        }
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val data = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(data, offset, count - offset)
            if (read < 0) throw EOFException("Root shell 資料讀取中斷")
            offset += read
        }
        return data
    }

    private fun ByteArray.equalsAscii(expected: String): Boolean {
        if (size != expected.length) return false
        for (i in indices) {
            if (this[i].toInt() and 0xFF != expected[i].code) return false
        }
        return true
    }

    private fun scheduleIdleCloseLocked() {
        lastUsedNanos = System.nanoTime()
        idleCloseFuture?.cancel(false)
        idleCloseFuture = scheduler.schedule({
            lock.withLock {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastUsedNanos)
                if (elapsedMs >= IDLE_CLOSE_MS) {
                    destroySessionLocked()
                    idleCloseFuture = null
                }
            }
        }, IDLE_CLOSE_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelIdleCloseLocked() {
        idleCloseFuture?.cancel(false)
        idleCloseFuture = null
    }

    private fun destroySessionLocked() {
        activeSession?.destroy()
        activeSession = null
    }
}

internal fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

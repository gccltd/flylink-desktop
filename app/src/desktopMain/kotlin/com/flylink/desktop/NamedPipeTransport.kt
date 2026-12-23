package com.flylink.desktop

import com.flylink.shared.core.ipc.EngineIpc
import com.flylink.shared.core.ipc.EngineTransport
import com.flylink.shared.core.ipc.IpcException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Windows Named Pipe transport for the Compose JVM host.
 *
 * The JVM reaches `\\.\pipe\<name>` through [RandomAccessFile] — the exact
 * path proven on Yi's PC on 2026-12-18 (PipeClient.java) and now used by
 * the formal app instead of a probe. Framing is newline-delimited JSON
 * envelopes, one outstanding request at a time (see EngineIpcClient).
 *
 * Timeout discipline (nine-item #5): reads run on a daemon thread with a
 * hard bound; on timeout the pipe is closed, so a late frame can never be
 * consumed as the answer to a later request. The reader thread is a
 * daemon and the pipe close unblocks it, so nothing leaks past the app.
 */
class NamedPipeTransport(pipeName: String = defaultPipeName()) : EngineTransport {

    private val pipePath: String
    private var pipe: RandomAccessFile? = null
    private var reader = newReader()

    private fun newReader() = Executors.newSingleThreadExecutor { r ->
        Thread(r, "flylink-pipe-reader").apply { isDaemon = true }
    }

    init {
        require(pipeName.matches(Regex("[A-Za-z0-9._-]{1,64}"))) {
            "invalid pipe name: $pipeName"
        }
        pipePath = "\\\\.\\pipe\\$pipeName"
    }

    override fun exchange(frame: String, timeoutMs: Long): String {
        val raf = open()
        try {
            raf.write((frame + "\n").toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            close()
            throw IpcException("IPC_CLOSED", "pipe write failed: ${e.message}")
        }
        if (reader.isShutdown) reader = newReader()
        val future = reader.submit<String> { readFrame(raf) }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            close() // discard channel: late frame dies with it
            throw IpcException("IPC_TIMEOUT", "no helper receipt within ${timeoutMs}ms")
        } catch (e: Exception) {
            close()
            val cause = e.cause
            if (cause is IpcException) throw cause
            throw IpcException("IPC_CLOSED", "pipe read failed: ${cause?.message ?: e.message}")
        }
    }

    override fun close() {
        runCatching { pipe?.close() }
        pipe = null
        reader.shutdownNow()
    }

    private fun open(): RandomAccessFile {
        pipe?.let { return it }
        // Bounded retry with classified failures. Java maps every
        // CreateFile error on a pipe to FileNotFoundException, so the
        // message is the only signal: not-found (service stopped /
        // restarting), busy (the single served instance is taken by a
        // previous session still tearing down), and access-denied
        // (pipe DACL bound to another SID, e.g. a stale instance from
        // before an upgrade). The old code collapsed all of these —
        // and helper-closed-pipe — into IPC_UNAUTHORIZED after only
        // ~2s, which is shorter than an MSI service restart or the
        // SCM recovery delay (5s), so an upgrade race surfaced as a
        // permanent-looking authorization failure (Yi, v0.1.10).
        // Retry not-found/busy for up to ~12s and access-denied for
        // ~4s (a fresh instance with the right DACL replaces the
        // stale one during upgrade), then fail with the real class.
        val deadline = System.nanoTime() + OPEN_RETRY_TOTAL_MS * 1_000_000L
        val deniedDeadline = System.nanoTime() + OPEN_DENIED_RETRY_MS * 1_000_000L
        var lastCode = "ENGINE_NOT_RUNNING"
        var lastError: Exception? = null
        while (true) {
            try {
                val raf = RandomAccessFile(pipePath, "rw")
                pipe = raf
                return raf
            } catch (e: IOException) {
                lastError = e
                lastCode = classifyPipeOpenError(e.message)
            }
            val limit = if (lastCode == "IPC_ACCESS_DENIED") deniedDeadline else deadline
            if (System.nanoTime() >= limit) break
            Thread.sleep(OPEN_RETRY_MS)
        }
        throw IpcException(lastCode, "cannot open pipe: ${lastError?.message}")
    }

    private fun readFrame(raf: RandomAccessFile): String {
        val buf = ArrayList<Byte>(512)
        while (true) {
            val b = raf.read()
            if (b < 0) {
                throw IpcException("IPC_CLOSED", "helper closed the pipe")
            }
            if (b == '\n'.code) break
            buf.add(b.toByte())
            if (buf.size > EngineIpc.MAX_MESSAGE_BYTES) {
                throw IpcException("IPC_MESSAGE_TOO_LARGE", "helper frame exceeds 64 KiB cap")
            }
        }
        val bytes = ByteArray(buf.size) { buf[it] }
        return String(bytes, Charsets.UTF_8).trimEnd('\r')
    }

    companion object {
        fun isWindows(): Boolean =
            System.getProperty("os.name")?.lowercase()?.contains("win") == true

        private const val OPEN_RETRY_MS = 100L
        private const val OPEN_RETRY_TOTAL_MS = 12_000L
        private const val OPEN_DENIED_RETRY_MS = 4_000L

        /**
         * CreateFile error message -> IPC class. Windows messages are
         * localized, so match the English shapes plus the numeric
         * hints Java sometimes appends; anything unrecognized stays
         * ENGINE_NOT_RUNNING (the retry loop already waited).
         */
        fun classifyPipeOpenError(message: String?): String {
            val m = message?.lowercase().orEmpty()
            return when {
                "access is denied" in m || "access denied" in m ||
                    "permission denied" in m -> "IPC_ACCESS_DENIED"
                "pipe instances are busy" in m || "pipe is busy" in m ||
                    "all pipe" in m -> "IPC_PIPE_BUSY"
                else -> "ENGINE_NOT_RUNNING"
            }
        }

        /** Env override exists for tests/CI (unique pipe per run). */
        fun defaultPipeName(): String =
            System.getenv("FLYLINK_PIPE_NAME")?.takeIf { it.isNotBlank() }
                ?: System.getProperty("flylink.pipe.name")?.takeIf { it.isNotBlank() }
                ?: EngineIpc.DEFAULT_PIPE_NAME
    }
}

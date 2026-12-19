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
            throw IpcException("IPC_UNAUTHORIZED", "pipe write failed: ${e.message}")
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
            throw IpcException("IPC_UNAUTHORIZED", "pipe read failed: ${cause?.message ?: e.message}")
        }
    }

    override fun close() {
        runCatching { pipe?.close() }
        pipe = null
        reader.shutdownNow()
    }

    private fun open(): RandomAccessFile {
        pipe?.let { return it }
        // Bounded retry: after a disconnect the helper needs a moment to
        // create the next pipe instance, and during a service restart the
        // pipe briefly does not exist. Retrying for up to ~2s turns that
        // race into a clean reconnect; a helper that is truly not running
        // still fails honestly with ENGINE_NOT_RUNNING, never simulated.
        var lastError: Exception? = null
        repeat(OPEN_ATTEMPTS) { attempt ->
            try {
                val raf = RandomAccessFile(pipePath, "rw")
                pipe = raf
                return raf
            } catch (e: FileNotFoundException) {
                lastError = e
            } catch (e: IOException) {
                // ERROR_PIPE_BUSY surfaces as IOException: all instances
                // are taken, retry until one frees up or we give up.
                lastError = e
            }
            if (attempt < OPEN_ATTEMPTS - 1) Thread.sleep(OPEN_RETRY_MS)
        }
        if (lastError is FileNotFoundException) {
            throw IpcException("ENGINE_NOT_RUNNING", "引擎服务未运行")
        }
        throw IpcException("IPC_UNAUTHORIZED", "cannot open pipe: ${lastError?.message}")
    }

    private fun readFrame(raf: RandomAccessFile): String {
        val buf = ArrayList<Byte>(512)
        while (true) {
            val b = raf.read()
            if (b < 0) {
                throw IpcException("IPC_UNAUTHORIZED", "helper closed the pipe")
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

        private const val OPEN_ATTEMPTS = 40
        private const val OPEN_RETRY_MS = 50L

        /** Env override exists for tests/CI (unique pipe per run). */
        fun defaultPipeName(): String =
            System.getenv("FLYLINK_PIPE_NAME")?.takeIf { it.isNotBlank() }
                ?: System.getProperty("flylink.pipe.name")?.takeIf { it.isNotBlank() }
                ?: EngineIpc.DEFAULT_PIPE_NAME
    }
}

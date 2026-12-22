package com.flylink.desktop

import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Single-instance guard for the desktop app (Yi 2026-12-22: repeat
 * launches / shortcut clicks must not open a second window).
 *
 * Before this, every launch started a full second JVM: a second
 * window, a second tray icon, a second account sync and a second
 * engine controller racing the first one. Nothing in the entry
 * point checked for an already-running copy.
 *
 * Mechanism, per user and per backend namespace (production and an
 * isolated backend deliberately keep separate instances, matching
 * their separate session/device storage):
 *
 *  - The first process takes an OS file lock on
 *    ~/.flylink/single-instance-<namespace>.lock and holds it for
 *    its whole lifetime. The OS releases the lock when the process
 *    dies, however it dies, so a crash can never wedge the next
 *    launch.
 *  - It also listens on a loopback socket with an ephemeral port
 *    and publishes "port token" in
 *    ~/.flylink/single-instance-<namespace>.endpoint. The token is
 *    random per run, so a stale endpoint left by a crashed run can
 *    never wake (or be mistaken for) a later run.
 *  - A second launch fails the lock, reads the endpoint, sends
 *    "SHOW <token>", waits for the primary to acknowledge, and
 *    exits without creating a window, tray icon or controllers.
 *    The primary's wake handler shows / un-minimizes / fronts the
 *    existing window (the same openMain path as tray double-click).
 *  - If the endpoint is not readable yet (primary still starting)
 *    or stale (primary replaced it), the second launch retries for
 *    a few seconds. If it still cannot reach the primary it exits
 *    anyway: opening a second window is the defect being fixed,
 *    and the lock proves a primary is alive.
 *  - If the lock file cannot even be created (broken home dir),
 *    acquisition fails open and the app starts unguarded rather
 *    than not starting at all; the failure is logged.
 */
class SingleInstance private constructor(
    private val lockFile: File,
    private val endpointFile: File,
    private val lockChannel: RandomAccessFile,
    private val lock: FileLock,
    private val server: ServerSocket,
    private val token: String,
) {
    @Volatile
    private var wakeHandler: (() -> Unit)? = null

    @Volatile
    private var pendingWake = false

    @Volatile
    private var closed = false

    /**
     * Register the "show the existing window" callback. A wake that
     * arrived before registration (second launch during startup) is
     * delivered immediately, once.
     */
    fun setWakeHandler(handler: () -> Unit) {
        wakeHandler = handler
        if (pendingWake) {
            pendingWake = false
            handler()
        }
    }

    private fun onShowRequest() {
        val handler = wakeHandler
        if (handler != null) {
            handler()
        } else {
            pendingWake = true
        }
    }

    private fun serve() {
        thread(name = "flylink-single-instance", isDaemon = true) {
            while (!closed) {
                val client = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                try {
                    client.soTimeout = 2_000
                    val line = client.getInputStream().bufferedReader().readLine()
                    if (line == "SHOW $token") {
                        onShowRequest()
                        client.getOutputStream().write("OK\n".toByteArray())
                        client.getOutputStream().flush()
                    }
                } catch (e: Exception) {
                    // A malformed/stale probe must never kill the listener.
                } finally {
                    try {
                        client.close()
                    } catch (e: Exception) {
                        // ignore
                    }
                }
            }
        }
    }

    /** Release the lock and remove our endpoint (only if still ours). */
    fun close() {
        if (closed) return
        closed = true
        try {
            server.close()
        } catch (e: Exception) {
            // ignore
        }
        try {
            val current = endpointFile.takeIf { it.isFile }?.readText()?.trim()
            if (current != null && current.endsWith(token)) {
                endpointFile.delete()
            }
        } catch (e: Exception) {
            // ignore: a stale endpoint is harmless (token-checked)
        }
        try {
            lock.release()
        } catch (e: Exception) {
            // ignore
        }
        try {
            lockChannel.close()
        } catch (e: Exception) {
            // ignore
        }
    }

    sealed interface Result {
        /** This process is the one instance; keep [instance] alive. */
        data class Primary(val instance: SingleInstance) : Result

        /**
         * Another instance is already running. [woke] is true when
         * it acknowledged the show request. The caller must exit
         * without opening a window either way.
         */
        data class Secondary(val woke: Boolean) : Result

        /** Guard unavailable (IO failure); start unguarded, logged. */
        data class Unguarded(val reason: String) : Result
    }

    companion object {
        private const val WAKE_RETRY_MS = 5_000L
        private const val WAKE_RETRY_STEP_MS = 150L

        fun defaultDir(): File = File(System.getProperty("user.home"), ".flylink")

        fun acquire(
            namespace: String,
            dir: File = defaultDir(),
        ): Result {
            val safeNamespace = namespace.replace(Regex("[^A-Za-z0-9._-]"), "-")
            val lockFile = File(dir, "single-instance-$safeNamespace.lock")
            val endpointFile = File(dir, "single-instance-$safeNamespace.endpoint")
            val channel = try {
                dir.mkdirs()
                RandomAccessFile(lockFile, "rw")
            } catch (e: Exception) {
                return Result.Unguarded("cannot open ${lockFile.path}: ${e.message}")
            }
            val lock = try {
                channel.channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                null
            } catch (e: Exception) {
                try {
                    channel.close()
                } catch (ignored: Exception) {
                    // ignore
                }
                return Result.Unguarded("cannot lock ${lockFile.path}: ${e.message}")
            }
            if (lock == null) {
                try {
                    channel.close()
                } catch (e: Exception) {
                    // ignore
                }
                return Result.Secondary(woke = wakePrimary(endpointFile))
            }
            // We hold the lock: we are the primary. Publish the wake
            // endpoint; if that fails we still hold the lock, so a
            // second launch exits (it just cannot wake us).
            val token = UUID.randomUUID().toString()
            val server = try {
                ServerSocket(0, 8, InetAddress.getLoopbackAddress())
            } catch (e: Exception) {
                try {
                    lock.release()
                    channel.close()
                } catch (ignored: Exception) {
                    // ignore
                }
                return Result.Unguarded("cannot listen on loopback: ${e.message}")
            }
            try {
                endpointFile.writeText("${server.localPort} $token\n")
            } catch (e: Exception) {
                System.err.println(
                    "FlyLink single-instance: cannot publish endpoint " +
                        "${endpointFile.path}: ${e.message} (second launches " +
                        "will exit without waking this window)",
                )
            }
            val instance = SingleInstance(
                lockFile = lockFile,
                endpointFile = endpointFile,
                lockChannel = channel,
                lock = lock,
                server = server,
                token = token,
            )
            instance.serve()
            Runtime.getRuntime().addShutdownHook(
                Thread { instance.close() },
            )
            return Result.Primary(instance)
        }

        private fun wakePrimary(endpointFile: File): Boolean {
            val deadline = System.currentTimeMillis() + WAKE_RETRY_MS
            while (true) {
                if (tryWakeOnce(endpointFile)) return true
                if (System.currentTimeMillis() >= deadline) return false
                try {
                    Thread.sleep(WAKE_RETRY_STEP_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }

        private fun tryWakeOnce(endpointFile: File): Boolean {
            val parts = try {
                endpointFile.readText().trim().split(Regex("\\s+"))
            } catch (e: Exception) {
                return false
            }
            if (parts.size != 2) return false
            val port = parts[0].toIntOrNull() ?: return false
            val token = parts[1]
            return try {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(InetAddress.getLoopbackAddress(), port),
                        1_000,
                    )
                    socket.soTimeout = 2_000
                    socket.getOutputStream().write("SHOW $token\n".toByteArray())
                    socket.getOutputStream().flush()
                    socket.getInputStream().bufferedReader().readLine() == "OK"
                }
            } catch (e: Exception) {
                false
            }
        }
    }
}

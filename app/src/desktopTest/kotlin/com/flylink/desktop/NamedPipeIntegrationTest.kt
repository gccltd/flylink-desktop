package com.flylink.desktop

import com.flylink.shared.core.ipc.EngineIpcClient
import com.flylink.shared.core.ipc.EngineState
import com.flylink.shared.core.ipc.IpcException
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Real Compose-JVM-host -> Windows Named Pipe -> real helper evidence
 * (nine-item #1/#2/#6/#8 against the actual pipe, not a fake).
 *
 * Runs only when FLYLINK_HELPER_EXE points at a built flylink-engine
 * executable (Windows CI step / Yi PC). Everywhere else it skips, and a
 * skip is not evidence — docs/NAMED-PIPE-NINE-ITEMS.md records where it
 * actually ran.
 */
class NamedPipeIntegrationTest {

    @Test
    fun jvmHostTalksToRealHelperOverNamedPipe() {
        val exe = System.getProperty("flylink.helper.exe")
        assumeTrue("FLYLINK_HELPER_EXE not set; real-pipe E2E skipped", exe != null)
        assumeTrue("Named Pipe E2E requires Windows", NamedPipeTransport.isWindows())
        val exeFile = File(exe!!)
        assertTrue(exeFile.isFile, "helper exe not found: $exe")

        val pipeName = System.getProperty("flylink.pipe.name")
            ?.takeIf { it.isNotBlank() }
            ?: "flylink-engine-e2e-${ProcessHandle.current().pid()}"
        val process = ProcessBuilder(exeFile.absolutePath)
            .redirectErrorStream(true)
            .apply {
                environment()["FLYLINK_PIPE_NAME"] = pipeName
                // Dev/CI only: SSH/CI client tokens carry the NETWORK
                // group, which the production DACL denies. Forwarded
                // only when the test host explicitly sets it.
                System.getProperty("flylink.pipe.allowNetworkLogon")?.let {
                    environment()["FLYLINK_PIPE_ALLOW_NETWORK_LOGON"] = it
                }
            }
            .start()
        try {
            // Helper logs engine configuration + startup recovery first,
            // then prints a ready line once the pipe instance exists.
            val reader = process.inputStream.bufferedReader()
            var ready: String? = null
            repeat(20) {
                val line = reader.readLine() ?: return@repeat
                if (line.contains("pipe ready")) {
                    ready = line
                    return@repeat
                }
            }
            assertTrue(
                ready != null,
                "helper did not report pipe ready",
            )

            val client = EngineIpcClient(
                { NamedPipeTransport(pipeName) },
                clockMs = { System.currentTimeMillis() },
            )
            val hello = client.connect()
            assertEquals("flylink-engine", hello.service)
            assertTrue(hello.sessionId.isNotBlank())
            // Honest state: engine is not started, helper must say so.
            assertEquals(EngineState.DISCONNECTED, client.status())
            // engine.start without grant/config must be refused, and the
            // refusal must not flip the reported state.
            val e = assertFailsWith<IpcException> {
                client.request("engine.start", mapOf("stagedConfigRef" to "stg-none"))
            }
            assertTrue(
                e.code in setOf("GRANT_INVALID", "CONFIG_INVALID", "GRANT_NOT_CONFIGURED"),
                "unexpected start refusal code: ${e.code}",
            )
            assertEquals(EngineState.DISCONNECTED, client.status())
            // Illegal command is rejected client-side before the pipe.
            assertFailsWith<IpcException> { client.request("shell.exec") }
            val firstSession = hello.sessionId
            client.disconnect()

            // Reconnect: fresh server session, hello re-run (item #6).
            val hello2 = client.connect()
            assertTrue(hello2.sessionId != firstSession, "session must rotate on reconnect")
            assertEquals(EngineState.DISCONNECTED, client.status())
            assertEquals(EngineState.DISCONNECTED, client.stopEngine())
            client.disconnect()
        } finally {
            process.destroy()
            process.waitFor()
        }
    }
}

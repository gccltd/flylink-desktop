package com.flylink.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pipe-open error classification (v0.1.11): Java maps every CreateFile
 * pipe error to FileNotFoundException, so busy / access-denied /
 * not-found must be told apart by message instead of collapsing into
 * IPC_UNAUTHORIZED (Yi v0.1.10: upgrade race showed as authorization
 * failure with "restart FlinkVPN" advice).
 */
class IpcSelfHealTest {

    @Test
    fun pipeOpenErrorsClassifyByMessage() {
        assertEquals(
            "IPC_ACCESS_DENIED",
            NamedPipeTransport.classifyPipeOpenError(
                "\\\\.\\pipe\\flylink-engine-v1 (Access is denied)",
            ),
        )
        assertEquals(
            "IPC_PIPE_BUSY",
            NamedPipeTransport.classifyPipeOpenError(
                "All pipe instances are busy.",
            ),
        )
        assertEquals(
            "ENGINE_NOT_RUNNING",
            NamedPipeTransport.classifyPipeOpenError(
                "\\\\.\\pipe\\flylink-engine-v1 (The system cannot find the file specified)",
            ),
        )
        assertEquals(
            "ENGINE_NOT_RUNNING",
            NamedPipeTransport.classifyPipeOpenError(null),
        )
    }
}

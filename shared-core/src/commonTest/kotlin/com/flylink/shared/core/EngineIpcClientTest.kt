package com.flylink.shared.core

import com.flylink.shared.core.ipc.EngineIpc
import com.flylink.shared.core.ipc.EngineIpcClient
import com.flylink.shared.core.ipc.EngineState
import com.flylink.shared.core.ipc.EngineTransport
import com.flylink.shared.core.ipc.Envelope
import com.flylink.shared.core.ipc.IpcException
import com.flylink.shared.core.ipc.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Nine-item acceptance, client side (WINDOWS-POC-GATE §1.1). The fake
 * transport stands in for the pipe; the real Named Pipe path is exercised
 * by the Windows integration test in :app against the real helper.
 */
class EngineIpcClientTest {

    /** Scriptable transport: handler maps request envelope -> response frame. */
    private class FakeTransport(
        var handler: (Envelope) -> String,
    ) : EngineTransport {
        val sent = ArrayList<String>()
        var closed = false
        override fun exchange(frame: String, timeoutMs: Long): String {
            sent.add(frame)
            return handler(Envelope.decode(frame))
        }
        override fun close() { closed = true }
    }

    private fun okReceipt(
        req: Envelope,
        payload: Map<String, Any?> = emptyMap(),
        session: String? = req.sessionId,
        v: Int = 1,
        id: String = req.id,
    ): String = Envelope(
        v = v, id = id, type = req.type + ".result", sessionId = session,
        ts = 0, payload = payload, ok = true, error = null,
    ).encode()

    private fun helloPayload(session: String = "sess-1") = mapOf<String, Any?>(
        "service" to EngineIpc.SERVICE_NAME,
        "pid" to 4242L,
        "supported" to listOf(1L),
        "sessionId" to session,
        "state" to "DISCONNECTED",
    )

    private fun connectedClient(
        extra: (Envelope) -> String = { okReceipt(it, mapOf("state" to "DISCONNECTED")) },
    ): Pair<EngineIpcClient, FakeTransport> {
        val fake = FakeTransport { req ->
            if (req.type == "ipc.hello") okReceipt(req, helloPayload(), session = "sess-1")
            else extra(req)
        }
        val client = EngineIpcClient({ fake })
        client.connect()
        return client to fake
    }

    @Test
    fun item1ConnectionHelloAndHonestStatus() {
        val (client, _) = connectedClient()
        assertTrue(client.isConnected)
        assertEquals("sess-1", client.sessionId)
        // Helper reports DISCONNECTED; client must relay exactly that.
        assertEquals(EngineState.DISCONNECTED, client.status())
    }

    @Test
    fun item1FailedHelloLeavesNoSession() {
        val fake = FakeTransport { throw IpcException("IPC_TIMEOUT", "no helper") }
        val client = EngineIpcClient({ fake })
        assertFailsWith<IpcException> { client.connect() }
        assertFalse(client.isConnected)
        assertTrue(fake.closed)
    }

    @Test
    fun item2ImpersonatingPipeIdentityRejected() {
        val fake = FakeTransport { req ->
            okReceipt(
                req,
                helloPayload() + ("service" to "not-flylink"),
                session = "sess-x",
            )
        }
        val client = EngineIpcClient({ fake })
        val e = assertFailsWith<IpcException> { client.connect() }
        assertEquals("IPC_UNAUTHORIZED", e.code)
        assertFalse(client.isConnected)
    }

    @Test
    fun item4ResponseIdMismatchRejected() {
        val (client, _) = connectedClient { req ->
            okReceipt(req, mapOf("state" to "CONNECTED"), id = "e999-999")
        }
        val e = assertFailsWith<IpcException> { client.status() }
        assertEquals("IPC_BAD_REQUEST", e.code)
    }

    @Test
    fun item4RequestIdsAreUniquePerRequest() {
        val (client, fake) = connectedClient()
        client.status()
        client.status()
        val ids = fake.sent.map { Envelope.decode(it).id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun item5TimeoutInvalidatesSession() {
        var calls = 0
        val fake = FakeTransport { req ->
            calls++
            if (req.type == "ipc.hello") {
                okReceipt(req, helloPayload(), session = "sess-1")
            } else {
                throw IpcException("IPC_TIMEOUT", "bounded wait exceeded")
            }
        }
        val client = EngineIpcClient({ fake })
        client.connect()
        val e = assertFailsWith<IpcException> { client.status() }
        assertEquals("IPC_TIMEOUT", e.code)
        // Late frame can never answer a later request: channel is closed
        // and the session is gone.
        assertFalse(client.isConnected)
        assertTrue(fake.closed)
        assertEquals(2, calls)
    }

    @Test
    fun item6ReconnectGetsFreshSessionAndEpoch() {
        var sessionSeq = 0
        val transports = ArrayList<FakeTransport>()
        val client = EngineIpcClient({
            sessionSeq++
            val mine = "sess-$sessionSeq"
            FakeTransport { req ->
                if (req.type == "ipc.hello") {
                    okReceipt(req, helloPayload(mine), session = mine)
                } else {
                    okReceipt(req, mapOf("state" to "DISCONNECTED"))
                }
            }.also { transports.add(it) }
        })
        assertEquals("sess-1", client.connect().sessionId)
        client.disconnect()
        assertFalse(client.isConnected)
        assertEquals("sess-2", client.connect().sessionId)
        client.status()
        val secondIds = transports[1].sent.map { Envelope.decode(it).id }
        assertTrue(secondIds.all { it.startsWith("e2-") }, "new epoch ids: $secondIds")
        // Frames on the new connection carry only the new session.
        val statusFrame = Envelope.decode(transports[1].sent.last())
        assertEquals("sess-2", statusFrame.sessionId)
    }

    @Test
    fun item7VersionMismatchRejected() {
        val fake = FakeTransport { req ->
            okReceipt(
                req,
                helloPayload() + ("supported" to listOf(2L)),
                session = "sess-1",
            )
        }
        val client = EngineIpcClient({ fake })
        val e = assertFailsWith<IpcException> { client.connect() }
        assertEquals("IPC_VERSION_UNSUPPORTED", e.code)

        val (client2, _) = connectedClient { req ->
            okReceipt(req, mapOf("state" to "DISCONNECTED"), v = 2)
        }
        val e2 = assertFailsWith<IpcException> { client2.status() }
        assertEquals("IPC_VERSION_UNSUPPORTED", e2.code)
    }

    @Test
    fun item8IllegalCommandsNeverSent() {
        val (client, fake) = connectedClient()
        val before = fake.sent.size
        val e = assertFailsWith<IpcException> { client.request("shell.exec") }
        assertEquals("IPC_UNKNOWN_TYPE", e.code)
        val e2 = assertFailsWith<IpcException> {
            client.request("engine.start", mapOf("nested" to mapOf("path" to "C:\\evil.exe")))
        }
        assertEquals("IPC_BAD_REQUEST", e2.code)
        val e3 = assertFailsWith<IpcException> {
            client.request("engine.start", mapOf("url" to "https://example.invalid"))
        }
        assertEquals("IPC_BAD_REQUEST", e3.code)
        assertEquals(before, fake.sent.size, "illegal frames must not reach the pipe")
    }

    @Test
    fun item9ReplayedResponseIdRejected() {
        // Server (or attacker) answers the second request with a replay of
        // the first response frame: id mismatch against the outstanding
        // request rejects it.
        var firstResponse: String? = null
        val (client, _) = connectedClient { req ->
            val resp = okReceipt(req, mapOf("state" to "DISCONNECTED"))
            if (firstResponse == null) {
                firstResponse = resp
                resp
            } else {
                firstResponse!!
            }
        }
        assertEquals(EngineState.DISCONNECTED, client.status())
        assertFailsWith<IpcException> { client.status() }
    }

    @Test
    fun errorReceiptSurfacesCode() {
        val (client, _) = connectedClient { req ->
            Envelope(
                v = 1, id = req.id, type = req.type + ".result",
                sessionId = req.sessionId, ts = 0, payload = emptyMap(),
                ok = false,
                error = com.flylink.shared.core.ipc.IpcError(
                    "GRANT_INVALID", "grant required", false,
                ),
            ).encode()
        }
        val e = assertFailsWith<IpcException> {
            client.request("engine.start", mapOf("stagedConfigRef" to "stg-1"))
        }
        assertEquals("GRANT_INVALID", e.code)
    }
}

class JsonCodecTest {
    @Test
    fun roundTripEnvelopeShapes() {
        val value = mapOf<String, Any?>(
            "s" to "中文 \"quoted\" \\ \n",
            "n" to 42L,
            "d" to 1.5,
            "b" to true,
            "z" to null,
            "list" to listOf(1L, "two", false),
            "obj" to mapOf("k" to "v"),
        )
        assertEquals(value, Json.parse(Json.encode(value)))
    }

    @Test
    fun malformedInputRejected() {
        for (bad in listOf("", "{", "{\"a\":}", "[1,]", "tru", "{\"a\":1} extra", "\"unterminated")) {
            assertFailsWith<IllegalArgumentException>("should reject: $bad") { Json.parse(bad) }
        }
    }

    @Test
    fun envelopeDecodeRejectsOversizeAndGarbage() {
        assertFailsWith<IpcException> { Envelope.decode("not json") }
        assertFailsWith<IpcException> { Envelope.decode("{\"v\":1}") }
        val big = "{\"v\":1,\"id\":\"x\",\"type\":\"t\",\"payload\":{\"d\":\"" +
            "a".repeat(EngineIpc.MAX_MESSAGE_BYTES) + "\"}}"
        val e = assertFailsWith<IpcException> { Envelope.decode(big) }
        assertEquals("IPC_MESSAGE_TOO_LARGE", e.code)
    }
}

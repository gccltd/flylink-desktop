package com.flylink.shared.core.ipc

/**
 * Client half of IPC-01. Blocking by design (hosts run it off the UI
 * thread); one outstanding request at a time per connection, which makes
 * request-ID correlation exact and out-of-order/late frames detectable.
 *
 * Nine-item mapping (client side):
 * 1. Connection — [connect] performs ipc.hello and only then reports a
 *    session; any failure throws, the caller stays honestly disconnected.
 * 2. Bidirectional identity — the hello receipt must name
 *    [EngineIpc.SERVICE_NAME] and protocol v1; an impersonating pipe that
 *    answers with another identity is rejected. (The helper verifying the
 *    client's SID/PID/session is the other half, in windows/helper.)
 * 4. Request IDs — ids are unique per epoch (`e<epoch>-<seq>`); a response
 *    whose id/type/session does not match the outstanding request is
 *    rejected, as is a second response reusing an earlier id.
 * 5. Timeout — per-type bounded timeouts; a timeout invalidates the
 *    session and closes the transport so late frames cannot pollute a
 *    later session.
 * 6. Disconnect/reconnect — [disconnect] bumps the epoch and drops the
 *    session; reconnecting re-runs hello and gets a fresh server session.
 *    Old session ids are never reused.
 * 7. Version — hello negotiates v1; a receipt advertising no v1 support,
 *    or any frame with v != 1, is rejected.
 * 8. Illegal commands — non-whitelist types and forbidden payload keys
 *    (path/command/cmd/url/executable/shell, at any nesting depth) are
 *    rejected before anything is sent.
 * 9. Replay — duplicate response ids within an epoch are rejected; the
 *    helper additionally dedups (epoch,id) and binds frames to the
 *    server-issued session, so captured frames die on reconnect.
 * Item 3 (ACL/SID) is enforced by the helper's pipe DACL, not here.
 */
class EngineIpcClient(
    private val transportFactory: () -> EngineTransport,
    private val clockMs: () -> Long = { 0L },
) {
    private var transport: EngineTransport? = null
    private var epoch: Long = 0
    private var seq: Long = 0
    private val seenResponseIds = HashSet<String>()

    var sessionId: String? = null
        private set

    val isConnected: Boolean get() = transport != null && sessionId != null

    /** Opens a transport and performs the hello handshake. */
    fun connect(): HelloReceipt {
        disconnect()
        epoch++
        seq = 0
        seenResponseIds.clear()
        val t = transportFactory()
        transport = t
        try {
            val resp = requestLocked("ipc.hello", mapOf("client" to "flylink-desktop"))
            val p = resp.payload
            val service = p["service"] as? String
            if (service != EngineIpc.SERVICE_NAME) {
                throw IpcException(
                    "IPC_UNAUTHORIZED",
                    "pipe identity mismatch: expected ${EngineIpc.SERVICE_NAME}, got $service",
                )
            }
            val supported = (p["supported"] as? List<*>)
                ?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
            if (EngineIpc.PROTOCOL_VERSION !in supported) {
                throw IpcException(
                    "IPC_VERSION_UNSUPPORTED",
                    "service does not support protocol v${EngineIpc.PROTOCOL_VERSION}: $supported",
                )
            }
            val session = p["sessionId"] as? String
                ?: throw IpcException("IPC_BAD_REQUEST", "hello receipt missing sessionId")
            sessionId = session
            return HelloReceipt(
                sessionId = session,
                service = service,
                servicePid = (p["pid"] as? Number)?.toLong(),
                supportedVersions = supported,
                engineState = parseEngineState(p["state"] as? String),
            )
        } catch (e: Exception) {
            // A failed handshake must not leave a half-open session behind.
            runCatching { t.close() }
            transport = null
            sessionId = null
            throw e
        }
    }

    /** Sends one whitelisted request and returns its verified receipt. */
    fun request(type: String, payload: Map<String, Any?> = emptyMap()): Envelope {
        check(isConnected) { "not connected: call connect() first" }
        return requestLocked(type, payload)
    }

    fun status(): EngineState {
        val resp = request("engine.status")
        return parseEngineState(resp.payload["state"] as? String)
    }

    /** Asks the helper to stop the engine; returns its reported state. */
    fun stopEngine(): EngineState {
        val resp = request("engine.stop")
        return parseEngineState(resp.payload["state"] as? String)
    }

    /** Closes the transport and invalidates the session (new epoch next). */
    fun disconnect() {
        runCatching { transport?.close() }
        transport = null
        sessionId = null
    }

    private fun requestLocked(type: String, payload: Map<String, Any?>): Envelope {
        if (type !in EngineIpc.WHITELIST) {
            throw IpcException("IPC_UNKNOWN_TYPE", "type not whitelisted: $type")
        }
        rejectForbiddenKeys(payload)
        val t = transport ?: throw IpcException("IPC_UNAUTHORIZED", "no transport")
        seq++
        val id = "e$epoch-$seq"
        val frame = Envelope(
            v = EngineIpc.PROTOCOL_VERSION,
            id = id,
            type = type,
            sessionId = sessionId,
            ts = clockMs(),
            payload = payload,
            ok = null,
            error = null,
        ).encode()
        if (frame.encodeToByteArray().size > EngineIpc.MAX_MESSAGE_BYTES) {
            throw IpcException("IPC_MESSAGE_TOO_LARGE", "request exceeds 64 KiB cap")
        }
        val timeoutMs = EngineIpc.TIMEOUTS_MS[type] ?: 10_000
        val raw = try {
            t.exchange(frame, timeoutMs)
        } catch (e: IpcException) {
            if (e.code == "IPC_TIMEOUT") invalidateAfterTimeout()
            throw e
        }
        val resp = Envelope.decode(raw)
        if (resp.v != EngineIpc.PROTOCOL_VERSION) {
            throw IpcException("IPC_VERSION_UNSUPPORTED", "response v=${resp.v}")
        }
        if (resp.id != id) {
            throw IpcException(
                "IPC_BAD_REQUEST",
                "response id mismatch: sent $id, got ${resp.id} (late or replayed frame)",
            )
        }
        if (!seenResponseIds.add(resp.id)) {
            throw IpcException("IPC_BAD_REQUEST", "duplicate response id: ${resp.id}")
        }
        if (resp.type != "$type.result") {
            throw IpcException("IPC_BAD_REQUEST", "response type mismatch: ${resp.type}")
        }
        val expectedSession = sessionId
        if (expectedSession != null && resp.sessionId != null && resp.sessionId != expectedSession) {
            throw IpcException("IPC_UNAUTHORIZED", "response session mismatch")
        }
        if (resp.ok != true) {
            val err = resp.error
            throw IpcException(err?.code ?: "IPC_BAD_REQUEST", err?.message ?: "request failed")
        }
        return resp
    }

    private fun invalidateAfterTimeout() {
        // The channel may still deliver the late frame; closing it here is
        // what guarantees that frame can never answer a later request.
        runCatching { transport?.close() }
        transport = null
        sessionId = null
    }

    private fun rejectForbiddenKeys(value: Any?) {
        when (value) {
            is Map<*, *> -> for ((k, v) in value) {
                if (k is String && k.lowercase() in EngineIpc.FORBIDDEN_PAYLOAD_KEYS) {
                    throw IpcException("IPC_BAD_REQUEST", "forbidden payload key: $k")
                }
                rejectForbiddenKeys(v)
            }
            is List<*> -> value.forEach { rejectForbiddenKeys(it) }
            else -> Unit
        }
    }

    private fun parseEngineState(raw: String?): EngineState = when (raw) {
        "DISCONNECTED" -> EngineState.DISCONNECTED
        "CONNECTED" -> EngineState.CONNECTED
        "BUSY" -> EngineState.BUSY
        else -> EngineState.UNKNOWN
    }
}

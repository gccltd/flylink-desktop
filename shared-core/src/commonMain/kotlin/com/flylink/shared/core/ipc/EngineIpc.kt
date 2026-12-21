package com.flylink.shared.core.ipc

/**
 * Engine IPC contract (IPC-01, 04-ipc-contracts.md) as shared code.
 *
 * One envelope shape on every platform: Windows Named Pipe today, macOS
 * Native Host bridge later. The nine-item acceptance (WINDOWS-POC-GATE
 * §1.1) maps onto this file + [EngineIpcClient] + the Windows helper:
 * connection, bidirectional identity, ACL/SID (helper side), request IDs,
 * timeouts, disconnect/reconnect, version negotiation, illegal commands,
 * replay. See docs/NAMED-PIPE-NINE-ITEMS.md for the item-by-item ledger.
 */
object EngineIpc {
    const val PROTOCOL_VERSION = 1
    const val MAX_MESSAGE_BYTES = 64 * 1024
    const val MAX_CONFIG_BYTES = 2 * 1024 * 1024
    const val MAX_CHUNK_BYTES = 32 * 1024

    /** Identity the real engine service must present in its hello receipt. */
    const val SERVICE_NAME = "flylink-engine"

    /** Default Windows pipe name (without the \\.\pipe\ prefix). */
    const val DEFAULT_PIPE_NAME = "flylink-engine-v1"

    val WHITELIST: Set<String> = setOf(
        "ipc.hello", "config.begin", "config.chunk", "config.commit",
        "config.abort", "grant.challenge", "engine.start", "engine.stop",
        // Subscription-link mode: locally generated single-node
        // projection, no Grant; helper whitelist-validates it.
        "engine.startLocal",
        "engine.status", "engine.subscribe", "engine.diagnostics",
        // BE-GRANT provisioning: device proof only; issuer/keys/paths
        // never cross IPC (helper fetches grant-keys itself).
        "helper.provisionChallenge", "helper.provision",
        "helper.provisionStatus",
    )

    /** Bounded per-type timeouts (04 §2.4 design values). */
    val TIMEOUTS_MS: Map<String, Long> = mapOf(
        "ipc.hello" to 5_000,
        "engine.status" to 5_000,
        "engine.subscribe" to 5_000,
        "config.begin" to 10_000,
        "config.commit" to 10_000,
        "config.abort" to 10_000,
        "engine.start" to 60_000,
        "engine.startLocal" to 60_000,
        "engine.stop" to 60_000,
        "engine.diagnostics" to 10_000,
        "grant.challenge" to 10_000,
        "helper.provisionChallenge" to 10_000,
        // Provision includes the helper's grant-keys HTTPS fetch.
        "helper.provision" to 30_000,
        "helper.provisionStatus" to 10_000,
        "config.chunk" to 10_000,
    )

    /** Payload keys that must never cross IPC (arbitrary path/cmd/url). */
    val FORBIDDEN_PAYLOAD_KEYS: Set<String> = setOf(
        "path", "command", "cmd", "url", "executable", "shell",
    )
}

data class IpcError(val code: String, val message: String, val retryable: Boolean)

data class Envelope(
    val v: Int,
    val id: String,
    val type: String,
    val sessionId: String?,
    val ts: Long,
    val payload: Map<String, Any?>,
    val ok: Boolean?,
    val error: IpcError?,
) {
    fun encode(): String {
        val m = LinkedHashMap<String, Any?>()
        m["v"] = v
        m["id"] = id
        m["type"] = type
        if (sessionId != null) m["sessionId"] = sessionId
        m["ts"] = ts
        if (payload.isNotEmpty()) m["payload"] = payload
        if (ok != null) m["ok"] = ok
        if (error != null) {
            m["error"] = mapOf(
                "code" to error.code,
                "message" to error.message,
                "retryable" to error.retryable,
            )
        }
        return Json.encode(m)
    }

    companion object {
        /** Strict decode; malformed frames throw [IpcException]. */
        fun decode(frame: String): Envelope {
            if (frame.encodeToByteArray().size > EngineIpc.MAX_MESSAGE_BYTES) {
                throw IpcException("IPC_MESSAGE_TOO_LARGE", "frame exceeds 64 KiB cap")
            }
            val root = try {
                Json.parse(frame)
            } catch (e: IllegalArgumentException) {
                throw IpcException("IPC_BAD_REQUEST", "malformed frame: ${e.message}")
            }
            val obj = root as? Map<*, *>
                ?: throw IpcException("IPC_BAD_REQUEST", "frame is not an object")
            fun str(key: String): String? = obj[key] as? String
            val v = (obj["v"] as? Number)?.toInt()
                ?: throw IpcException("IPC_BAD_REQUEST", "missing v")
            val id = str("id")?.takeIf { it.isNotEmpty() }
                ?: throw IpcException("IPC_BAD_REQUEST", "missing id")
            val type = str("type")?.takeIf { it.isNotEmpty() }
                ?: throw IpcException("IPC_BAD_REQUEST", "missing type")
            @Suppress("UNCHECKED_CAST")
            val payload = (obj["payload"] as? Map<String, Any?>) ?: emptyMap()
            val errObj = obj["error"] as? Map<*, *>
            val error = errObj?.let {
                IpcError(
                    code = it["code"] as? String ?: "IPC_BAD_REQUEST",
                    message = it["message"] as? String ?: "",
                    retryable = it["retryable"] as? Boolean ?: false,
                )
            }
            return Envelope(
                v = v,
                id = id,
                type = type,
                sessionId = str("sessionId"),
                ts = (obj["ts"] as? Number)?.toLong() ?: 0L,
                payload = payload,
                ok = obj["ok"] as? Boolean,
                error = error,
            )
        }
    }
}

class IpcException(val code: String, message: String) : Exception("$code: $message")

/** Engine state exactly as reported by the helper receipt. */
enum class EngineState { DISCONNECTED, CONNECTED, BUSY, UNKNOWN }

data class HelloReceipt(
    val sessionId: String,
    val service: String,
    val servicePid: Long?,
    val supportedVersions: List<Int>,
    val engineState: EngineState,
)

/**
 * One request/response frame exchange over a platform transport
 * (Windows Named Pipe, test fake, future macOS bridge). Implementations
 * must enforce [timeoutMs] as a hard bound: on timeout they throw
 * [IpcException] with code IPC_TIMEOUT and discard the channel so a late
 * response can never be read as the answer to a later request.
 */
interface EngineTransport {
    fun exchange(frame: String, timeoutMs: Long): String
    fun close()
}

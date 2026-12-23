package com.flylink.desktop.grant

import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.ipc.Json
import com.flylink.desktop.sendWithDirectFallback
import com.flylink.desktop.systemProxySelector
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.Properties

/**
 * Backend half of BE-GRANT-01 as the desktop client sees it.
 *
 * Endpoints follow contract v1 (finalised 2026-12-19):
 *   POST /api/desktop/devices/register  -> { device_id, device_key_id }
 *   POST /api/desktop/grants            -> { grant, config_projection
 *                                            (base64url), expires_at_ms,
 *                                            grant_id }
 *   GET  /api/desktop/grant-keys        -> fetched by the helper
 *                                            itself, never by the client
 *   error body { error: { code } } or { code }
 * Requests send snake_case as in the contract.
 *
 * Offline is fail-closed (D5): a network failure while asking for a
 * Grant refuses the new connection with a plain explanation; it never
 * falls back to a cached Grant (there is no cache) or a subscription
 * link.
 */
interface GrantBackend {
    /** Registers this device key; returns the server device_id. */
    fun registerDevice(accessToken: String, registration: DeviceRegistration): String

    /** Applies for a one-connection Grant + config projection. */
    fun requestGrant(accessToken: String, request: GrantRequest): GrantIssued
}

data class DeviceRegistration(
    val publicKey: DevicePublicKey,
    val clientNonce: String,
    val issuedAtMs: Long,
    /** Base64url ES256 signature over the 9-field proof payload. */
    val proofSignature: String,
)

data class GrantRequest(
    val deviceId: String,
    val challenge: DeviceChallenge,
    val configHash: String,
    val nodeId: String,
    val mode: String,
    val idempotencyKey: String,
    val issuedAtMs: Long,
    /** Base64url ES256 signature over the grant proof payload. */
    val proofSignature: String,
) {
    override fun toString(): String =
        "GrantRequest(deviceId=$deviceId, nodeId=$nodeId, mode=$mode, proof=[REDACTED])"
}

/**
 * Remembers the server device_id for this device key. device_id is
 * not a credential (every Grant application still needs the private
 * key signature), so a plain properties file is acceptable; the key
 * fingerprint is stored alongside so a replaced key re-registers
 * instead of presenting a stale id.
 */
interface DeviceIdStore {
    fun load(keyFingerprint: String): String?
    fun save(keyFingerprint: String, deviceId: String)
    fun clear()
}

class FileDeviceIdStore(
    private val file: File = File(
        System.getProperty("user.home"), ".flylink/device.properties",
    ),
) : DeviceIdStore {
    override fun load(keyFingerprint: String): String? {
        if (!file.isFile) return null
        val props = Properties()
        try {
            file.inputStream().use { props.load(it) }
        } catch (e: Exception) {
            return null
        }
        if (props.getProperty(KEY_FINGERPRINT) != keyFingerprint) return null
        return props.getProperty(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }
    }

    override fun save(keyFingerprint: String, deviceId: String) {
        val props = Properties()
        props.setProperty(KEY_FINGERPRINT, keyFingerprint)
        props.setProperty(KEY_DEVICE_ID, deviceId)
        try {
            file.parentFile?.mkdirs()
            file.outputStream().use { props.store(it, "FlinkVPN device registration") }
        } catch (e: Exception) {
            // Losing the cache only costs a re-registration next time;
            // it must not fail the connection the user just asked for.
        }
    }

    override fun clear() {
        runCatching { file.delete() }
    }

    private companion object {
        const val KEY_FINGERPRINT = "keyFingerprint"
        const val KEY_DEVICE_ID = "deviceId"
    }
}

class HttpGrantBackend(
    private val http: HttpClient = HttpClient.newBuilder()
        .proxy(systemProxySelector())
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
    private val config: DesktopBackendConfig =
        DesktopBackendConfig.production(),
) : GrantBackend {
    private val apiOrigin: String get() = config.grantOrigin

    override fun registerDevice(
        accessToken: String,
        registration: DeviceRegistration,
    ): String {
        val body = Json.encode(
            mapOf(
                "platform" to "windows",
                "audience" to "flylink-desktop",
                "alg" to "ES256",
                "key_grade" to registration.publicKey.grade.wireName,
                "public_key" to mapOf(
                    "kty" to "EC",
                    "crv" to "P-256",
                    "x" to registration.publicKey.x,
                    "y" to registration.publicKey.y,
                ),
                "client_nonce" to registration.clientNonce,
                "issued_at_ms" to registration.issuedAtMs,
                "proof_signature" to registration.proofSignature,
            ),
        )
        val response = post("/api/desktop/devices/register", accessToken, body, null)
        val root = parseObject(response)
        // device_key_id is sha256("<x>.<y>") by contract; a mismatch
        // means the registration result is not for this device key
        // and must not be provisioned into the helper.
        val deviceKeyId = stringField(root, "device_key_id", "deviceKeyId")
        if (deviceKeyId != null &&
            deviceKeyId != registration.publicKey.fingerprint
        ) {
            throw ConnectFailure.denied(
                GrantDenyReason.UNKNOWN, "REGISTER_DEVICE_KEY_MISMATCH",
            )
        }
        return stringField(root, "device_id", "deviceId")
            ?: throw ConnectFailure.denied(GrantDenyReason.UNKNOWN, "REGISTER_NO_DEVICE_ID")
    }

    override fun requestGrant(accessToken: String, request: GrantRequest): GrantIssued {
        val body = Json.encode(
            mapOf(
                "device_id" to request.deviceId,
                "session_id" to request.challenge.sessionId,
                "challenge_id" to request.challenge.challengeId,
                "challenge_nonce" to request.challenge.nonce,
                "config_hash" to request.configHash,
                "node_id" to request.nodeId,
                "mode" to request.mode,
                "issued_at_ms" to request.issuedAtMs,
                "proof_signature" to request.proofSignature,
            ),
        )
        val response = post(
            "/api/desktop/grants", accessToken, body, request.idempotencyKey,
        )
        return parseGrantIssued(response)
    }

    private fun post(
        path: String,
        accessToken: String,
        jsonBody: String,
        idempotencyKey: String?,
    ): String {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create(apiOrigin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $accessToken")
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey)
        }
        val response = try {
            http.sendWithDirectFallback(
                builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        } catch (e: Exception) {
            // Fail-closed offline (D5). The exception text may contain
            // the URL but never the token/grant; we drop it entirely.
            throw ConnectFailure.denied(GrantDenyReason.OFFLINE, "GRANT_SERVICE_UNREACHABLE")
        }
        if (response.body().length > MAX_RESPONSE_BYTES) {
            throw ConnectFailure.denied(GrantDenyReason.UNKNOWN, "GRANT_RESPONSE_TOO_LARGE")
        }
        if (response.statusCode() !in 200..299) {
            throw mapGrantError(response.statusCode(), response.body())
        }
        return response.body()
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 2_097_152
    }
}

internal fun parseObject(body: String): Map<*, *> =
    runCatching { Json.parse(body) }.getOrNull() as? Map<*, *>
        ?: throw ConnectFailure.denied(GrantDenyReason.UNKNOWN, "GRANT_BAD_RESPONSE")

internal fun stringField(root: Map<*, *>, vararg names: String): String? =
    names.firstNotNullOfOrNull { (root[it] as? String)?.takeIf { s -> s.isNotBlank() } }

internal fun longField(root: Map<*, *>, vararg names: String): Long? =
    names.firstNotNullOfOrNull { (root[it] as? Number)?.toLong() }

/** Parses a Grant issuance; the projection must be base64 bytes. */
internal fun parseGrantIssued(body: String): GrantIssued {
    val root = parseObject(body)
    val grant = stringField(root, "grant")
        ?: throw ConnectFailure.denied(GrantDenyReason.UNKNOWN, "GRANT_MISSING")
    val projectionB64 = stringField(
        root, "config_projection", "configProjection",
    ) ?: throw ConnectFailure.denied(GrantDenyReason.UNKNOWN, "CONFIG_PROJECTION_MISSING")
    val projection = try {
        Base64.getDecoder().decode(projectionB64)
    } catch (e: IllegalArgumentException) {
        try {
            Base64.getUrlDecoder().decode(projectionB64)
        } catch (e2: IllegalArgumentException) {
            throw ConnectFailure.denied(
                GrantDenyReason.UNKNOWN, "CONFIG_PROJECTION_BAD_BASE64",
            )
        }
    }
    if (projection.isEmpty() || projection.size > MAX_CONFIG_BYTES) {
        projection.fill(0)
        throw ConnectFailure.denied(GrantDenyReason.UNKNOWN, "CONFIG_PROJECTION_SIZE")
    }
    return GrantIssued(
        grant = grant,
        configProjection = projection,
        expiresAtMs = longField(root, "expires_at_ms", "expiresAtMs"),
    )
}

private const val MAX_CONFIG_BYTES = 2 * 1024 * 1024

/**
 * Maps a backend refusal to the plain-language reason. Unknown codes
 * stay UNKNOWN with the code preserved for support, never guessed
 * into a friendlier but wrong explanation.
 */
internal fun mapGrantError(status: Int, body: String): ConnectFailure {
    val root = runCatching { Json.parse(body) }.getOrNull() as? Map<*, *>
    val errorObj = root?.get("error") as? Map<*, *>
    val code = (errorObj?.get("code") as? String)
        ?: (root?.get("code") as? String)
        ?: "HTTP_$status"
    val reason = when {
        status == 401 -> GrantDenyReason.SESSION_EXPIRED
        code in setOf(
            "ENTITLEMENT_EXPIRED", "SUBSCRIPTION_EXPIRED", "PLAN_EXPIRED",
            "GRANT_ENTITLEMENT_EXPIRED",
        ) -> GrantDenyReason.EXPIRED
        code in setOf(
            "TRAFFIC_EXHAUSTED", "QUOTA_EXHAUSTED", "ENTITLEMENT_EXHAUSTED",
            "GRANT_TRAFFIC_EXHAUSTED",
        ) -> GrantDenyReason.EXHAUSTED
        code in setOf(
            "DEVICE_LIMIT_EXCEEDED", "DEVICE_LIMIT", "MAX_DEVICES_EXCEEDED",
        ) -> GrantDenyReason.DEVICE_LIMIT
        code in setOf(
            "DEVICE_NOT_REGISTERED", "DEVICE_UNKNOWN", "DEVICE_UNREGISTERED",
        ) -> GrantDenyReason.DEVICE_NOT_REGISTERED
        code in setOf("ACCOUNT_DISABLED", "ACCOUNT_SUSPENDED") ->
            GrantDenyReason.ACCOUNT_DISABLED
        code == "NODE_NOT_ENTITLED" -> GrantDenyReason.NODE_NOT_ENTITLED
        status >= 500 -> GrantDenyReason.OFFLINE
        else -> GrantDenyReason.UNKNOWN
    }
    return ConnectFailure.denied(reason, code)
}

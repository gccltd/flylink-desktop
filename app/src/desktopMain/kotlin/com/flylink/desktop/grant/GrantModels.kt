package com.flylink.desktop.grant

import com.flylink.desktop.tr
import com.flylink.shared.core.routing.SplitSettings
import java.security.MessageDigest
import java.util.Base64

/**
 * BE-GRANT-01 client-side connection contract (M2, desktop chaining).
 *
 * Yi approved the 10 decisions on 2026-12-19 (all as recommended):
 * ES256, config projection issued with the Grant, device limit from the
 * plan's max_devices in one pool, fail-closed offline, software keys
 * allowed with a registered grade (TPM preferred, D6).
 *
 * Wire shapes follow contract v1 (be-grant-01-contract-v1.md,
 * finalised 2026-12-19).
 *
 * Hard rules honoured here:
 * - The Grant text is never cached, never logged, never put in
 *   toString(); the config projection lives only in a ByteArray that
 *   the caller wipes after staging it to the helper.
 * - Nothing in this package can mark the UI connected; only a helper
 *   CONNECTED receipt does that (EngineController).
 */

/** The three plain-language failure classes the UI must keep apart. */
enum class ConnectFailureCategory(val plainLabel: String, val plainLabelEn: String) {
    /** Engine service/helper not reachable or not started. */
    SERVICE_NOT_STARTED("连接服务未启动", "Connection service not running"),

    /** Backend refused authorisation (or no session/node to ask with). */
    AUTHORIZATION_DENIED("还不能连接", "Cannot connect yet"),

    /** Helper/engine/node failed after authorisation was granted. */
    NODE_FAILURE("连接失败", "Connection failed"),
}

/** Why authorisation was refused, in words Yi/users can act on. */
enum class GrantDenyReason(val plainMessage: String, val plainMessageEn: String) {
    EXPIRED("套餐已到期，续费后才能连接。", "Your plan has expired. Renew it to connect."),
    EXHAUSTED("本期流量已用完，暂时不能连接。", "You have used up this period's data, so connecting is paused."),
    DEVICE_LIMIT(
        "已绑定的设备达到套餐上限，请先在用户中心解绑一台旧设备再试。",
        "Your plan's device limit is reached. Unbind an old device in the user center, then try again.",
    ),
    DEVICE_NOT_REGISTERED(
        "这台设备还没有完成登记，已自动重试登记，请再点一次连接。",
        "This device is not registered yet. Registration was retried; tap Connect again.",
    ),
    ACCOUNT_DISABLED(
        "账号已被停用，不能连接，请联系客服。",
        "Your account is disabled and cannot connect. Please contact support.",
    ),
    SESSION_EXPIRED(
        "登录状态已失效，请重新登录后再连接。",
        "Your sign-in has expired. Sign in again, then connect.",
    ),
    NOT_SIGNED_IN("请先登录，再点连接。", "Sign in first, then tap Connect."),
    NO_NODE_SELECTED("请先选择一个节点，再点连接。", "Select a node first, then tap Connect."),
    NODE_ID_UNAVAILABLE(
        "这个节点暂时还不能连接，请换一个节点或稍后同步重试。",
        "This node cannot be used yet. Pick another node or sync and try again later.",
    ),
    NODE_NOT_ENTITLED(
        "这个节点不在当前套餐可用范围内，请换一个节点或手动同步后重试。",
        "This node is not included in your current plan. Pick another node or sync and try again.",
    ),
    OFFLINE(
        "连不上服务器，暂时不能新建连接（已连接的不会被断开）。",
        "Cannot reach the server, so new connections are paused (existing ones stay up).",
    ),
    UNKNOWN("服务器拒绝了这次连接，请稍后再试。", "The server refused this connection. Please try again later."),
}

/** One connection failure, already classified for the UI. */
class ConnectFailure(
    val category: ConnectFailureCategory,
    val plainMessage: String,
    val code: String,
    val plainMessageEn: String = plainMessage,
) : Exception("$code: $plainMessage") {
    /** Full note shown in the UI, in the UI language: class first,
     * then the plain reason. plainMessage stays the Chinese
     * canonical reason the failure-hint matching keys on. */
    val uiNote: String
        get() = tr(
            "${category.plainLabel}：$plainMessage（$code）",
            "${category.plainLabelEn}: $plainMessageEn ($code)",
        )

    companion object {
        fun serviceNotStarted(code: String = "ENGINE_NOT_RUNNING") = ConnectFailure(
            ConnectFailureCategory.SERVICE_NOT_STARTED,
            // Deliberately no "try another node" advice: the node was
            // never reached, switching nodes cannot fix a dead service.
            "本机连接服务没有响应，自动恢复没有成功，请稍后再点连接。",
            code,
            "The local connection service is not responding and automatic recovery did not succeed. Tap Connect again later.",
        )

        fun denied(reason: GrantDenyReason, code: String = reason.name) = ConnectFailure(
            ConnectFailureCategory.AUTHORIZATION_DENIED,
            reason.plainMessage,
            code,
            reason.plainMessageEn,
        )

        fun nodeFailure(
            plainMessage: String, code: String, plainMessageEn: String = plainMessage,
        ) = ConnectFailure(
            ConnectFailureCategory.NODE_FAILURE,
            plainMessage,
            code,
            plainMessageEn,
        )
    }
}

/** What the user asked to connect to, captured at click time. */
data class ConnectIntent(
    val accessToken: String?,
    val nodeId: String?,
    val nodeName: String?,
    /**
     * Routing (split) mode wire name: global / rule / auto.
     * Part of the config-intent hash and the device proof, and sent
     * to the backend so the projection it issues carries the rules
     * for this mode. The legacy "default" reads as auto.
     */
    val mode: String = "default",
    /**
     * The user's full split settings behind [mode]. The client
     * validates + projects them before applying for a Grant so a
     * bad rule list fails here in plain words, never mid-connect;
     * the rules themselves are not uploaded by this client build
     * (backend contract, docs/SPLIT-ROUTING.md).
     */
    val splitSettings: SplitSettings? = null,
) {
    // Never print the token.
    override fun toString(): String =
        "ConnectIntent(nodeId=$nodeId, nodeName=$nodeName, mode=$mode, token=[REDACTED])"
}

/** Challenge issued by the local helper (CSPRNG three IDs). */
data class DeviceChallenge(
    val sessionId: String,
    val challengeId: String,
    /** Base64url of 32 CSPRNG bytes. */
    val nonce: String,
    val expiresAtMs: Long?,
)

/**
 * A freshly issued Grant plus the minimal config projection for this
 * one connection. [configProjection] is wiped by the caller right
 * after staging; [grant] is handed to the helper once and dropped.
 */
class GrantIssued(
    val grant: String,
    val configProjection: ByteArray,
    val expiresAtMs: Long?,
) {
    fun wipeConfig() {
        configProjection.fill(0)
    }

    override fun toString(): String =
        "GrantIssued(grant=[REDACTED], configBytes=${configProjection.size})"
}

/** Device key grade registered with the backend (D6: TPM preferred). */
enum class KeyGrade(val wireName: String) {
    TPM("tpm"),
    SOFTWARE("software"),
}

/** Public half of the device key; the private half never leaves CNG. */
data class DevicePublicKey(
    /** Base64url, 32-byte P-256 X coordinate. */
    val x: String,
    /** Base64url, 32-byte P-256 Y coordinate. */
    val y: String,
    val grade: KeyGrade,
    val keyName: String,
) {
    /** Stable fingerprint used to detect a replaced device key. */
    val fingerprint: String get() = sha256Hex("$x.$y".toByteArray(Charsets.UTF_8))
}

/**
 * Device key operations. Implementations must keep the private key
 * non-exportable (Windows CNG) and sign with ES256, returning the raw
 * JOSE r||s signature (64 bytes).
 */
interface DeviceKeyStore {
    fun ensureKey(): DevicePublicKey
    fun signEs256(data: ByteArray): ByteArray
}

fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }

fun base64Url(data: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(data)

fun base64UrlDecode(text: String): ByteArray =
    Base64.getUrlDecoder().decode(text)

/**
 * Request config_hash (contract v1): intent hash over node + mode.
 * The Grant's config_hash is a different value — sha256 of the
 * projection bytes — which the helper recomputes over staged bytes.
 */
fun configIntentHash(nodeId: String, mode: String): String =
    sha256Hex("flylink-config-v1|$nodeId|$mode".toByteArray(Charsets.UTF_8))

private fun canonical(fields: List<Pair<String, String>>): ByteArray =
    fields.joinToString("\n") { (k, v) -> "$k=$v" }
        .toByteArray(Charsets.UTF_8)

/**
 * The 9-field device registration proof. The signature covers every
 * field; tampering with any one must fail verification server-side
 * (audit G-26; contract v1 field order).
 */
fun registrationProofFields(
    publicKey: DevicePublicKey,
    clientNonce: String,
    issuedAtMs: Long,
): List<Pair<String, String>> = listOf(
    "v" to "1",
    "platform" to "windows",
    "audience" to "flylink-desktop",
    "alg" to "ES256",
    "key_grade" to publicKey.grade.wireName,
    "public_key_x" to publicKey.x,
    "public_key_y" to publicKey.y,
    "client_nonce" to clientNonce,
    "issued_at_ms" to issuedAtMs.toString(),
)

fun registrationProofPayload(
    publicKey: DevicePublicKey,
    clientNonce: String,
    issuedAtMs: Long,
): ByteArray = canonical(registrationProofFields(publicKey, clientNonce, issuedAtMs))

/**
 * Device proof for one Grant application: binds this device key to
 * this helper Challenge, this config intent and this idempotency key,
 * so a stolen device_id alone is useless (audit G-15).
 * Contract v1 field order.
 */
fun grantProofFields(
    deviceId: String,
    challenge: DeviceChallenge,
    configHash: String,
    nodeId: String,
    mode: String,
    idempotencyKey: String,
    issuedAtMs: Long,
): List<Pair<String, String>> = listOf(
    "v" to "1",
    "platform" to "windows",
    "audience" to "flylink-desktop",
    "device_id" to deviceId,
    "session_id" to challenge.sessionId,
    "challenge_id" to challenge.challengeId,
    "challenge_nonce" to challenge.nonce,
    "config_hash" to configHash,
    "node_id" to nodeId,
    "mode" to mode,
    "idempotency_key" to idempotencyKey,
    "issued_at_ms" to issuedAtMs.toString(),
)

fun grantProofPayload(
    deviceId: String,
    challenge: DeviceChallenge,
    configHash: String,
    nodeId: String,
    mode: String,
    idempotencyKey: String,
    issuedAtMs: Long,
): ByteArray = canonical(
    grantProofFields(
        deviceId, challenge, configHash, nodeId, mode, idempotencyKey, issuedAtMs,
    ),
)

/**
 * Device proof for helper provisioning (config delivery): binds the
 * registered device_id/device_key_id to the helper's one-time
 * provision challenge. The client never sends issuer, public keys or
 * paths to the helper — the helper fetches grant-keys itself from
 * the fixed origin and pins them (docs/BE-GRANT-PROVISIONING.md).
 * Field order mirrors provision.ProofPayload in the Go helper.
 */
fun provisionProofFields(
    deviceId: String,
    deviceKeyId: String,
    challengeId: String,
    challengeNonce: String,
    issuedAtMs: Long,
): List<Pair<String, String>> = listOf(
    "v" to "1",
    "purpose" to "helper-provision",
    "platform" to "windows",
    "audience" to "windows",
    "device_id" to deviceId,
    "device_key_id" to deviceKeyId,
    "challenge_id" to challengeId,
    "challenge_nonce" to challengeNonce,
    "issued_at_ms" to issuedAtMs.toString(),
)

fun provisionProofPayload(
    deviceId: String,
    deviceKeyId: String,
    challengeId: String,
    challengeNonce: String,
    issuedAtMs: Long,
): ByteArray = canonical(
    provisionProofFields(
        deviceId, deviceKeyId, challengeId, challengeNonce, issuedAtMs,
    ),
)

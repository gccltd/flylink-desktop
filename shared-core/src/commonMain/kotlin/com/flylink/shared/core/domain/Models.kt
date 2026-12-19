package com.flylink.shared.core.domain

/**
 * Platform-independent account / subscription / node models (Shared Core
 * first extraction batch). Field shapes mirror the FlyLink portal/admin
 * concepts; no pricing or plan catalogue is hard-coded here — plans are
 * server data, clients only render and reason about what they received.
 * Android keeps its own copies until a separately approved migration.
 */

data class Account(
    val id: String,
    val email: String,
) {
    /** Display-safe form: first char + domain, never the raw address. */
    fun maskedEmail(): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return "${email.first()}***${email.substring(at)}"
    }
}

enum class SubscriptionStatus { ACTIVE, EXPIRED, DISABLED, UNKNOWN }

data class Subscription(
    val id: String,
    val planName: String,
    val totalBytes: Long,
    val usedBytes: Long,
    val expiresAtEpochMs: Long,
    val status: SubscriptionStatus,
) {
    val remainingBytes: Long get() = (totalBytes - usedBytes).coerceAtLeast(0)

    /** 0.0..1.0; a zero/unknown quota reports 0 rather than dividing by 0. */
    val usageRatio: Double
        get() = if (totalBytes <= 0) 0.0
        else (usedBytes.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0)

    fun isUsable(nowEpochMs: Long): Boolean =
        status == SubscriptionStatus.ACTIVE &&
            nowEpochMs < expiresAtEpochMs &&
            remainingBytes > 0
}

enum class NodeSource { OWN, THIRD_PARTY }

data class Node(
    val id: String,
    val name: String,
    val region: String,
    val protocol: String,
    val source: NodeSource,
    val enabled: Boolean,
)

/**
 * Default node choice shared by clients: enabled nodes only, vless first
 * (the established FlyLink default), own nodes before third-party at the
 * same protocol, then name for determinism. Returns null when nothing is
 * enabled — callers must surface that honestly, not invent a node.
 */
fun selectPreferredNode(nodes: List<Node>): Node? =
    nodes.filter { it.enabled }
        .sortedWith(
            compareBy<Node> { if (it.protocol.equals("vless", ignoreCase = true)) 0 else 1 }
                .thenBy { if (it.source == NodeSource.OWN) 0 else 1 }
                .thenBy { it.name },
        )
        .firstOrNull()

/** Server/API error as clients should present it: code + plain message. */
data class ApiError(
    val code: String,
    val message: String,
    val retryable: Boolean,
) {
    /** Plain-language line for the UI; unknown codes stay generic. */
    fun plainMessage(): String = when (code) {
        "UNAUTHORIZED", "SESSION_EXPIRED" -> "登录已过期，请重新登录。"
        "INSUFFICIENT_BALANCE" -> "余额不足，请充值后再试。"
        "SUBSCRIPTION_EXPIRED" -> "订阅已到期，请续费后再试。"
        "RATE_LIMITED" -> "操作太频繁，请稍后再试。"
        else -> message.ifBlank { "操作失败，请稍后再试。" }
    }
}

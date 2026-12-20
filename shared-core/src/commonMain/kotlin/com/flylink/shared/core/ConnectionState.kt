package com.flylink.shared.core

/**
 * Connection lifecycle shared by every FlyLink client surface.
 *
 * Extracted from the desktop app shell into Shared Core (first extraction
 * batch, 2026-12-19) without behaviour change. Transitions are explicit and
 * guarded: an illegal transition returns the current state unchanged instead
 * of throwing, so a stale IPC event can never wedge the UI. [Connected] may
 * only be entered on an engine receipt (ENGINE_CONNECTED); no surface may
 * simulate a live connection.
 */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data object Connected : ConnectionState
    data object Disconnecting : ConnectionState
    data class Failed(val reason: String) : ConnectionState
}

enum class ConnectionEvent {
    CONNECT_REQUESTED,
    ENGINE_CONNECTED,
    DISCONNECT_REQUESTED,
    ENGINE_DISCONNECTED,
    ENGINE_FAILED,
}

fun ConnectionState.transition(
    event: ConnectionEvent,
    failureReason: String = "engine error",
): ConnectionState = when (this) {
    ConnectionState.Disconnected, is ConnectionState.Failed -> when (event) {
        ConnectionEvent.CONNECT_REQUESTED -> ConnectionState.Connecting
        else -> this
    }
    ConnectionState.Connecting -> when (event) {
        ConnectionEvent.ENGINE_CONNECTED -> ConnectionState.Connected
        ConnectionEvent.DISCONNECT_REQUESTED -> ConnectionState.Disconnecting
        ConnectionEvent.ENGINE_FAILED -> ConnectionState.Failed(failureReason)
        else -> this
    }
    ConnectionState.Connected -> when (event) {
        ConnectionEvent.DISCONNECT_REQUESTED -> ConnectionState.Disconnecting
        ConnectionEvent.ENGINE_FAILED -> ConnectionState.Failed(failureReason)
        else -> this
    }
    ConnectionState.Disconnecting -> when (event) {
        ConnectionEvent.ENGINE_DISCONNECTED -> ConnectionState.Disconnected
        ConnectionEvent.ENGINE_FAILED -> ConnectionState.Failed(failureReason)
        else -> this
    }
}

/**
 * Next-step hint for a failure, by cause. Engine-not-started and
 * grant/authorization failures must never suggest switching nodes —
 * the node is not the problem.
 */
fun connectionFailureHint(reason: String): String = when {
    reason.contains("引擎服务未运行") || reason.contains("引擎服务未就绪") ||
        reason.contains("ENGINE_NOT_RUNNING") || reason.contains("ENGINE_NOT_READY") ->
        "引擎服务未启动，请先启动引擎服务后再连接"
    reason.contains("授权") || reason.contains("GRANT", ignoreCase = true) ->
        "连接授权未通过，请重新登录或稍后再试"
    reason.contains("身份校验") || reason.contains("版本不兼容") ->
        "引擎服务校验未通过，请更新客户端后再试"
    // Engine IPC timeout, not node timeout ("节点连接超时" below).
    reason.contains("引擎") &&
        (reason.contains("超时") || reason.contains("无响应") ||
            reason.contains("timeout", ignoreCase = true)) ->
        "引擎服务无响应，请检查本机引擎服务后再试"
    else -> "连接失败，可重试或切换节点"
}

/** Plain-language label for the UI. No marketing claims, no fake status. */
fun ConnectionState.label(): String = when (this) {
    ConnectionState.Disconnected -> "未连接"
    ConnectionState.Connecting -> "连接中…"
    ConnectionState.Connected -> "已连接"
    ConnectionState.Disconnecting -> "断开中…"
    is ConnectionState.Failed -> "连接失败：$reason"
}

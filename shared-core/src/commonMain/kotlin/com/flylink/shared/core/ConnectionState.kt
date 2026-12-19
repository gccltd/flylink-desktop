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

/** Plain-language label for the UI. No marketing claims, no fake status. */
fun ConnectionState.label(): String = when (this) {
    ConnectionState.Disconnected -> "未连接"
    ConnectionState.Connecting -> "连接中…"
    ConnectionState.Connected -> "已连接"
    ConnectionState.Disconnecting -> "断开中…"
    is ConnectionState.Failed -> "连接失败：$reason"
}

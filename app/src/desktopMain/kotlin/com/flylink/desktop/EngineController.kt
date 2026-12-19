package com.flylink.desktop

import com.flylink.shared.core.ConnectionEvent
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.ipc.EngineIpcClient
import com.flylink.shared.core.ipc.EngineState
import com.flylink.shared.core.ipc.IpcException
import com.flylink.shared.core.transition
import java.util.concurrent.Executors

/** Immutable UI snapshot fed to [FlyLinkApp]. */
data class UiSnapshot(
    val state: ConnectionState = ConnectionState.Disconnected,
    val note: String = "开发版：登录后可查看订阅与节点；引擎授权接入完成后开放连接。",
    val buttonLabel: String = "连接",
    val buttonEnabled: Boolean = true,
)

/**
 * Owns the engine IPC client on a background thread and translates helper
 * receipts into UI state. The state machine only advances on receipts:
 *
 * - hello+status succeed and helper says DISCONNECTED -> stays
 *   [ConnectionState.Disconnected], note explains the engine service
 *   answered but account/grant are not wired yet (engine.start needs a
 *   staged config + Connection Grant; BE-GRANT-01 is still blocked, so
 *   this build never asks the helper to start and never fakes CONNECTED).
 * - helper says CONNECTED -> [ConnectionState.Connected]; button becomes
 *   断开 and sends a real engine.stop.
 * - helper unreachable / identity mismatch / timeout ->
 *   [ConnectionState.Failed] with the plain reason.
 */
class EngineController(
    private val clientFactory: () -> EngineIpcClient = {
        EngineIpcClient({ NamedPipeTransport() }, clockMs = { System.currentTimeMillis() })
    },
    private val onSnapshot: (UiSnapshot) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "flylink-engine-controller").apply { isDaemon = true }
    }
    private var client: EngineIpcClient? = null
    private var state: ConnectionState = ConnectionState.Disconnected

    fun onButtonClick() {
        when (state) {
            ConnectionState.Connected -> disconnectEngine()
            ConnectionState.Connecting, ConnectionState.Disconnecting -> Unit
            else -> probeEngine()
        }
    }

    private fun probeEngine() {
        state = state.transition(ConnectionEvent.CONNECT_REQUESTED)
        emit(note = "正在联系引擎服务…", enabled = false)
        executor.execute {
            try {
                val c = clientFactory()
                client = c
                val hello = c.connect()
                val engineState = c.status()
                when (engineState) {
                    EngineState.CONNECTED -> {
                        state = state.transition(ConnectionEvent.ENGINE_CONNECTED)
                        emit(
                            note = "引擎服务已确认连接（服务进程 ${hello.servicePid ?: "?"}）。",
                            label = "断开",
                        )
                    }
                    EngineState.BUSY -> {
                        state = ConnectionState.Disconnected
                        emit(note = "引擎服务正被其他会话占用，当前未连接。")
                    }
                    else -> {
                        // Honest disconnected: helper answered, engine is
                        // not started, and this build cannot start it yet.
                        state = ConnectionState.Disconnected
                        emit(
                            note = "引擎服务已响应（进程 ${hello.servicePid ?: "?"}），当前未连接。" +
                                "引擎授权接入完成后开放连接。",
                        )
                    }
                }
            } catch (e: IpcException) {
                state = state.transition(ConnectionEvent.ENGINE_FAILED, plainReason(e))
                emit(note = "引擎服务未就绪，请确认 FlyLink 引擎服务已启动后再试。")
            } catch (e: Exception) {
                state = state.transition(
                    ConnectionEvent.ENGINE_FAILED,
                    e.message ?: "未知错误",
                )
                emit(note = "联系引擎服务失败，请稍后再试。")
            }
        }
    }

    private fun disconnectEngine() {
        state = state.transition(ConnectionEvent.DISCONNECT_REQUESTED)
        emit(note = "正在断开…", enabled = false)
        executor.execute {
            try {
                val reported = client?.stopEngine()
                state = if (reported == EngineState.DISCONNECTED) {
                    state.transition(ConnectionEvent.ENGINE_DISCONNECTED)
                } else {
                    state.transition(
                        ConnectionEvent.ENGINE_FAILED,
                        "引擎服务未确认断开（$reported）",
                    )
                }
                emit(note = "开发版：登录后可查看订阅与节点；引擎授权接入完成后开放连接。")
            } catch (e: Exception) {
                state = state.transition(
                    ConnectionEvent.ENGINE_FAILED,
                    (e as? IpcException)?.let { plainReason(it) } ?: (e.message ?: "未知错误"),
                )
                emit(note = "断开失败，请稍后再试。")
            } finally {
                runCatching { client?.disconnect() }
                client = null
            }
        }
    }

    private fun plainReason(e: IpcException): String = when (e.code) {
        "ENGINE_NOT_RUNNING" -> "引擎服务未运行"
        "IPC_TIMEOUT" -> "引擎服务无响应（超时）"
        "IPC_UNAUTHORIZED" -> "引擎服务身份校验未通过"
        "IPC_VERSION_UNSUPPORTED" -> "引擎服务版本不兼容"
        else -> e.message ?: e.code
    }

    private fun emit(note: String, label: String = "连接", enabled: Boolean = true) {
        onSnapshot(
            UiSnapshot(
                state = state,
                note = note,
                buttonLabel = label,
                buttonEnabled = enabled,
            ),
        )
    }
}

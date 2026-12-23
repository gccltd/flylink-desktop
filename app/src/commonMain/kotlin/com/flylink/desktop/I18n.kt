package com.flylink.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.account.PlanState

/** UI language, chosen in Settings and persisted by the host. */
enum class UiLanguage { Zh, En }

/**
 * Current UI language as snapshot state: reading it during
 * composition recomposes the whole UI when the user switches in
 * Settings, and plain (non-composable) message builders that call
 * [tr] at creation time get the language in effect then.
 */
object LanguageState {
    var current: UiLanguage by mutableStateOf(UiLanguage.Zh)
}

/** Pick the string for the current UI language. */
fun tr(zh: String, en: String): String =
    if (LanguageState.current == UiLanguage.En) en else zh

fun ConnectionState.localizedLabel(): String = when (this) {
    ConnectionState.Disconnected -> tr("未连接", "Not connected")
    ConnectionState.Connecting -> tr("连接中…", "Connecting…")
    ConnectionState.Connected -> tr("已连接", "Connected")
    ConnectionState.Disconnecting -> tr("断开中…", "Disconnecting…")
    is ConnectionState.Failed -> tr("连接失败", "Connection failed")
}

/** Engine button labels are emitted in Chinese; map the known set. */
fun localizedButtonLabel(label: String): String = when (label) {
    "连接" -> tr("连接", "Connect")
    "断开" -> tr("断开", "Disconnect")
    "连接中…" -> tr("连接中…", "Connecting…")
    "断开中…" -> tr("断开中…", "Disconnecting…")
    else -> label
}

fun PlanState.localizedLabel(): String = when (this) {
    PlanState.NONE -> tr("暂无套餐", "No plan")
    PlanState.ACTIVE -> tr("生效中", "Active")
    PlanState.EXPIRED -> tr("已到期", "Expired")
    PlanState.EXHAUSTED -> tr("流量已用完", "Data used up")
    PlanState.DISABLED -> tr("已停用", "Disabled")
    PlanState.NOT_YET_ACTIVE -> tr("尚未生效", "Not yet active")
    PlanState.UNKNOWN -> tr("状态未知", "Status unknown")
}

/**
 * Home failure subtitle in the UI language and in user words (no
 * engine/grant internals). Cause classes mirror the shared-core
 * hint: service problems never suggest switching nodes.
 */
fun localizedFailureHint(reason: String): String = when {
    reason.contains("连接服务未启动") || reason.contains("连接服务没有响应") ||
        reason.contains("引擎服务未运行") || reason.contains("引擎服务未就绪") ||
        reason.contains("ENGINE_NOT_RUNNING") || reason.contains("ENGINE_NOT_READY") ->
        tr(
            "本机连接服务未启动，自动恢复没有成功，请稍后再点连接",
            "The local connection service is not running and automatic recovery did not succeed. Tap Connect again later",
        )
    reason.contains("版本过旧") || reason.contains("身份校验") ||
        reason.contains("版本不兼容") ->
        tr("客户端版本过旧，请更新后再试", "This app version is too old. Please update and try again")
    reason.contains("尚未就绪") || reason.contains("还没有准备好") ->
        tr("连接服务尚未就绪，请稍后再试", "The connection service is not ready yet. Please try again later")
    reason.contains("TUN") ->
        tr(
            "请先关闭其他代理软件的 TUN 模式",
            "Turn off the other proxy app's TUN mode first",
        )
    reason.contains("验证没有通过") || reason.contains("授权") ||
        reason.contains("GRANT", ignoreCase = true) ->
        tr("暂时无法连接，请查看下方说明", "Cannot connect right now. See the note below")
    else -> tr("暂时无法连接，请重试或切换节点", "Cannot connect right now. Retry or switch nodes")
}

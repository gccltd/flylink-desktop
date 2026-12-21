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
    is ConnectionState.Failed -> tr("连接失败：$reason", "Connection failed: $reason")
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

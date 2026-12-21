package com.flylink.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.routing.RuleAction
import com.flylink.shared.core.routing.SplitMode
import com.flylink.shared.core.routing.SplitSettings

/**
 * Node-page split-routing section (Yi concept 2026-12-22): three
 * line-wrapped mode cards （全局 / 规则 / 自动分流， auto recommended
 * and default), a current-route strip that follows the mode, and —
 * in rule mode — the rule list expanded under it.
 *
 * This is only the face of the PR #23 engine: the choice lives in
 * [SplitSettings], persists through UiSettings/SettingsStore, and
 * enters the connect chain as ConnectIntent.mode + split settings
 * (validated/projected client-side before the Grant application;
 * the backend embeds the rules in the projection and the helper
 * re-validates them — see docs/SPLIT-ROUTING.md). Switching while
 * connected takes effect on the next connect; nothing here claims
 * a live traffic change.
 */

/** One switchable row of the rule list: a group of atomic rules. */
data class SplitRuleGroup(
    val id: String,
    val ruleIds: List<String>,
    val action: RuleAction,
    /** True only when every rule in the group is enabled. */
    val enabled: Boolean,
    /** GeoIP row: data not staged yet, so it cannot be turned on. */
    val canTurnOn: Boolean = true,
)

/**
 * Groups the atomic engine rules into the concept list rows:
 * domestic direct, named foreign services via node, LAN direct,
 * the (disabled) domestic-IP GeoIP row, then any custom rules.
 * Order follows first-match order of the default list.
 */
fun splitRuleGroups(settings: SplitSettings): List<SplitRuleGroup> {
    fun group(id: String, match: (String) -> Boolean, canTurnOn: Boolean = true):
        SplitRuleGroup? {
        val rules = settings.rules.filter { match(it.id) }
        if (rules.isEmpty()) return null
        return SplitRuleGroup(
            id = id,
            ruleIds = rules.map { it.id },
            action = rules.first().action,
            enabled = rules.all { it.enabled },
            canTurnOn = canTurnOn,
        )
    }
    val groups = listOfNotNull(
        group("domestic") { it.startsWith("builtin-cn-") },
        group("proxy-services") { it.startsWith("proxy-") },
        group("lan") { it.startsWith("builtin-lan-") },
        group("geoip-cn", { it == "geoip-cn" }, canTurnOn = false),
    )
    val groupedIds = groups.flatMap { it.ruleIds }.toSet()
    val custom = settings.rules.filter { it.id !in groupedIds }
    return if (custom.isEmpty()) {
        groups
    } else {
        groups + SplitRuleGroup(
            id = "custom",
            ruleIds = custom.map { it.id },
            action = custom.first().action,
            enabled = custom.all { it.enabled },
        )
    }
}

/** Returns settings with every rule of [groupId] set to [enabled]. */
fun withSplitRuleGroupEnabled(
    settings: SplitSettings,
    groupId: String,
    enabled: Boolean,
): SplitSettings {
    val ids = splitRuleGroups(settings)
        .firstOrNull { it.id == groupId }?.ruleIds?.toSet() ?: return settings
    // The GeoIP row cannot be turned on until geo data is staged;
    // turning it off (e.g. from an old persisted file) stays allowed.
    if (enabled && groupId == "geoip-cn") return settings
    return settings.copy(
        rules = settings.rules.map {
            if (it.id in ids) it.copy(enabled = enabled) else it
        },
    )
}

@Composable
internal fun SplitModeSection(
    settings: SplitSettings,
    connected: Boolean,
    onChange: (SplitSettings) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("分流模式", "Split mode"),
                style = FlinkType.CardTitle, color = FlinkColors.Ink,
            )
            if (connected) {
                Spacer(Modifier.width(12.dp))
                Text(
                    tr(
                        "已连接，切换后下次连接生效",
                        "Connected — changes apply on the next connect",
                    ),
                    style = FlinkType.Small, color = FlinkColors.Muted,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth()) {
            SplitModeCard(
                title = tr("全局", "Global"),
                subtitle = tr("全部流量走节点", "All traffic via the node"),
                selected = settings.mode == SplitMode.GLOBAL,
                recommended = false,
                modifier = Modifier.weight(1f),
            ) { onChange(settings.copy(mode = SplitMode.GLOBAL)) }
            Spacer(Modifier.width(14.dp))
            SplitModeCard(
                title = tr("规则", "Rules"),
                subtitle = tr(
                    "按规则直连 / 走节点",
                    "Direct or via the node, by rule",
                ),
                selected = settings.mode == SplitMode.RULE,
                recommended = false,
                modifier = Modifier.weight(1f),
            ) { onChange(settings.copy(mode = SplitMode.RULE)) }
            Spacer(Modifier.width(14.dp))
            SplitModeCard(
                title = tr("自动分流", "Auto split"),
                subtitle = tr(
                    "国内直连 · 国外走节点",
                    "Domestic direct · overseas via the node",
                ),
                selected = settings.mode == SplitMode.AUTO,
                recommended = true,
                modifier = Modifier.weight(1f),
            ) { onChange(settings.copy(mode = SplitMode.AUTO)) }
        }
        Spacer(Modifier.height(12.dp))
        // Current-route strip: one line, follows the selected mode.
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(Color.White)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
                .padding(horizontal = 18.dp, vertical = 11.dp),
        ) {
            Text(
                when (settings.mode) {
                    SplitMode.GLOBAL -> tr(
                        "当前走向：  本机应用 → 全部走所选节点",
                        "Current route:  This device → everything via the selected node",
                    )
                    SplitMode.RULE -> tr(
                        "当前走向：  本机应用 → 按下方规则直连或走所选节点",
                        "Current route:  This device → direct or via the selected node, by the rules below",
                    )
                    SplitMode.AUTO -> tr(
                        "当前走向：  本机应用 → 国内直连  ·  国外走所选节点",
                        "Current route:  This device → domestic direct  ·  overseas via the selected node",
                    )
                },
                style = FlinkType.Body, color = FlinkColors.BodyDark,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (settings.mode == SplitMode.RULE) {
            Spacer(Modifier.height(12.dp))
            SplitRuleList(settings, onChange)
        }
    }
}

@Composable
private fun SplitModeCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    recommended: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier.height(76.dp).clip(shape)
            .background(if (selected) FlinkColors.SelectedBg else Color.White)
            .border(
                if (selected) 1.5.dp else 1.dp,
                if (selected) FlinkColors.Brand else FlinkColors.LineWrap,
                shape,
            )
            .clickable { onClick() }
            .semantics { contentDescription = title }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Radio: filled brand disc with a white check when selected
        // (concept), plain brand ring otherwise.
        Box(
            Modifier.size(22.dp).clip(CircleShape)
                .background(if (selected) FlinkColors.Brand else Color.White)
                .border(
                    1.5.dp,
                    if (selected) FlinkColors.Brand else Color(0xFF9DB8E8),
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Canvas(Modifier.size(12.dp)) {
                    drawLine(
                        Color.White,
                        Offset(size.width * 0.15f, size.height * 0.55f),
                        Offset(size.width * 0.42f, size.height * 0.8f),
                        strokeWidth = 2.2f,
                    )
                    drawLine(
                        Color.White,
                        Offset(size.width * 0.42f, size.height * 0.8f),
                        Offset(size.width * 0.88f, size.height * 0.22f),
                        strokeWidth = 2.2f,
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, style = FlinkType.Section,
                    color = FlinkColors.Ink, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (recommended) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        tr("推荐", "Recommended"),
                        style = FlinkType.CaptionStrong,
                        color = FlinkColors.Brand, maxLines = 1,
                    )
                }
            }
            Text(
                subtitle, style = FlinkType.Footer,
                color = FlinkColors.Muted, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun SplitRuleList(
    settings: SplitSettings,
    onChange: (SplitSettings) -> Unit,
) {
    Column {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 168.dp)
                .clip(RoundedCornerShape(14.dp)).background(Color.White)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState()),
        ) {
            val groups = splitRuleGroups(settings)
            groups.forEachIndexed { index, group ->
                if (index > 0) {
                    Box(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 18.dp).height(1.dp)
                            .background(FlinkColors.RowDivider),
                    )
                }
                val (label, detail) = when (group.id) {
                    "domestic" -> tr(
                        "国内域名与服务（微信 · 支付宝 · 淘宝等）",
                        "Domestic domains & services (WeChat, Alipay, Taobao…)",
                    ) to tr(
                        "直连 · ${group.ruleIds.size} 条规则",
                        "Direct · ${group.ruleIds.size} rules",
                    )
                    "proxy-services" -> tr(
                        "Google · YouTube · ChatGPT",
                        "Google · YouTube · ChatGPT",
                    ) to tr(
                        "走节点 · ${group.ruleIds.size} 条规则",
                        "Via node · ${group.ruleIds.size} rules",
                    )
                    "lan" -> tr("局域网", "Local network") to tr(
                        "直连 · ${group.ruleIds.size} 个网段",
                        "Direct · ${group.ruleIds.size} ranges",
                    )
                    "geoip-cn" -> tr("国内 IP 段", "Domestic IP ranges") to tr(
                        "直连 · 需 GeoIP 数据，暂不可开启",
                        "Direct · needs GeoIP data, cannot be turned on yet",
                    )
                    else -> tr("自定义规则", "Custom rules") to tr(
                        "${group.ruleIds.size} 条规则",
                        "${group.ruleIds.size} rules",
                    )
                }
                SplitRuleRow(
                    label = label,
                    detail = detail,
                    checked = group.enabled,
                    // GeoIP can only be switched off, never on, until
                    // geo data is staged in the package.
                    switchEnabled = group.canTurnOn || group.enabled,
                ) { enabled ->
                    onChange(withSplitRuleGroupEnabled(settings, group.id, enabled))
                }
            }
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 18.dp).height(1.dp)
                    .background(FlinkColors.RowDivider),
            )
            // Fallback row: switch on = via node, off = direct.
            SplitRuleRow(
                label = tr("其余流量（兜底）", "Everything else (fallback)"),
                detail = if (settings.fallbackAction == RuleAction.PROXY) {
                    tr("走节点", "Via node")
                } else {
                    tr("直连", "Direct")
                },
                checked = settings.fallbackAction == RuleAction.PROXY,
                switchEnabled = true,
            ) { viaNode ->
                onChange(
                    settings.copy(
                        fallbackAction = if (viaNode) {
                            RuleAction.PROXY
                        } else {
                            RuleAction.DIRECT
                        },
                    ),
                )
            }
        }
        Text(
            tr(
                "规则按顺序判断，先命中的生效；自动分流也会先用这些规则。",
                "Rules are checked in order, first match wins; auto split uses them first too.",
            ),
            style = FlinkType.Small, color = FlinkColors.Muted,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun SplitRuleRow(
    label: String,
    detail: String,
    checked: Boolean,
    switchEnabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label, style = FlinkType.RowTitleStrong,
                color = FlinkColors.Ink, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail, style = FlinkType.Small, color = FlinkColors.Muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        FlinkSwitch(checked = checked, enabled = switchEnabled, onChange = onChange)
    }
}

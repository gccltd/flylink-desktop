package com.flylink.desktop

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.routing.RuleAction
import com.flylink.shared.core.routing.SplitMode
import com.flylink.shared.core.routing.SplitSettings
import kotlin.math.roundToInt

/**
 * Node-page split-routing face (Yi concept 2026-12-22, node-page
 * upgrade): a compact segmented mode switch （全局 / 规则 / 自动分流）
 * with the current mode's one-line description and a 管理规则 entry
 * on the same row, plus the rule editor as a right-hand overlay
 * drawer. Switching modes never expands anything inline, so the
 * node list below keeps its position, height and scroll state.
 *
 * This is only the face of the PR #23 engine: the choice lives in
 * [SplitSettings], persists through UiSettings/SettingsStore, and
 * enters the connect chain as ConnectIntent.mode + split settings
 * (validated/projected client-side before the Grant application;
 * the backend embeds the rules in the projection and the helper
 * re-validates them — see docs/SPLIT-ROUTING.md). Switching while
 * connected takes effect on the next connect; nothing here claims
 * a live traffic change. The drawer edits a draft: switches only
 * touch the draft, 保存规则 commits through the same onChange the
 * old inline list used, and cancel / close / Esc discard it.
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
    fun group(id: String, canTurnOn: Boolean = true, match: (String) -> Boolean):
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
        group("geoip-cn", canTurnOn = false) { it == "geoip-cn" },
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

/** One-line mode description (zh, en), matching the real policy:
 * auto applies the enabled rules first and sends the rest via the
 * node, which is what the concept line summarises. */
fun splitModeDescription(mode: SplitMode): Pair<String, String> = when (mode) {
    SplitMode.GLOBAL -> "全部流量走所选节点" to "All traffic via the selected node"
    SplitMode.RULE -> "按已启用的规则分流" to "Split by the enabled rules"
    SplitMode.AUTO -> "国内直连，国外走所选节点" to
        "Domestic direct, overseas via the selected node"
}

/**
 * Rule-drawer width for a window [windowWidthDp] wide: about 37%
 * of the window, clamped to 380–560dp on regular windows and
 * shrinking with the window on narrow ones so a scrim strip of
 * the page always stays visible (concept 2026-12-22).
 */
fun ruleDrawerWidthDp(windowWidthDp: Int): Int {
    val target = (windowWidthDp * 0.37f).roundToInt()
    val clamped = target.coerceIn(380, 560)
    return clamped.coerceAtMost((windowWidthDp - 48).coerceAtLeast(280))
}

/**
 * Compact mode row: 分流模式 label, segmented switch, the current
 * mode's description, and the 管理规则 entry — one fixed-height
 * row, so the list below never moves when the mode changes.
 */
@Composable
internal fun SplitModeBar(
    settings: SplitSettings,
    connected: Boolean,
    manageFocus: FocusRequester,
    onManageRules: () -> Unit,
    onChange: (SplitSettings) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(42.dp)) {
        val showDescription = maxWidth >= 720.dp
        Row(
            Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("分流模式", "Split mode"),
                style = FlinkType.CardTitle, color = FlinkColors.Ink,
                maxLines = 1,
            )
            Spacer(Modifier.width(16.dp))
            Row(
                Modifier.clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFEEF3FA))
                    .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
                    .padding(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    SplitMode.GLOBAL to tr("全局", "Global"),
                    SplitMode.RULE to tr("规则", "Rules"),
                    SplitMode.AUTO to tr("自动分流", "Auto split"),
                ).forEach { (mode, label) ->
                    val selected = settings.mode == mode
                    val segInteraction = remember { MutableInteractionSource() }
                    val segHovered by segInteraction.collectIsHoveredAsState()
                    Box(
                        Modifier.height(36.dp).clip(RoundedCornerShape(9.dp))
                            .background(
                                when {
                                    selected -> FlinkColors.Brand
                                    segHovered -> FlinkColors.RowHover
                                    else -> Color.Transparent
                                },
                            )
                            .hoverable(segInteraction)
                            .clickable(
                                interactionSource = segInteraction,
                                indication = null,
                            ) {
                                if (!selected) {
                                    onChange(settings.copy(mode = mode))
                                }
                            }
                            .semantics { contentDescription = label }
                            .padding(horizontal = 20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label, maxLines = 1,
                            style = if (selected) {
                                FlinkType.BodyStrong
                            } else {
                                FlinkType.Body
                            },
                            color = if (selected) {
                                Color.White
                            } else {
                                FlinkColors.BodyDark
                            },
                        )
                    }
                }
            }
            if (showDescription) {
                Spacer(Modifier.width(16.dp))
                val (zh, en) = splitModeDescription(settings.mode)
                Text(
                    tr(zh, en) + if (connected) {
                        tr(
                            " · 已连接，切换后下次连接生效",
                            " · Connected, applies on next connect",
                        )
                    } else {
                        ""
                    },
                    style = FlinkType.Body, color = FlinkColors.Secondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Spacer(Modifier.width(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .focusRequester(manageFocus)
                    .focusable()
                    .clickable { onManageRules() }
                    .semantics {
                        contentDescription = tr("管理规则", "Manage rules")
                    }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            ) {
                SlidersGlyph(FlinkColors.Brand, 19)
                Spacer(Modifier.width(7.dp))
                Text(
                    tr("管理规则", "Manage rules"),
                    style = FlinkType.LinkStrong, color = FlinkColors.Brand,
                    maxLines = 1,
                )
                Spacer(Modifier.width(3.dp))
                Canvas(Modifier.size(12.dp)) {
                    drawLine(
                        FlinkColors.Brand,
                        Offset(size.width * 0.35f, size.height * 0.2f),
                        Offset(size.width * 0.65f, size.height * 0.5f),
                        strokeWidth = 1.8f,
                    )
                    drawLine(
                        FlinkColors.Brand,
                        Offset(size.width * 0.65f, size.height * 0.5f),
                        Offset(size.width * 0.35f, size.height * 0.8f),
                        strokeWidth = 1.8f,
                    )
                }
            }
        }
    }
}

/** Sliders (tune) glyph, same stroke style as the nav icons. */
@Composable
internal fun SlidersGlyph(color: Color, sizeDp: Int) {
    Canvas(Modifier.size(sizeDp.dp)) {
        val w = size.width
        val h = size.height
        // Three rails with a knob each (concept 管理规则 icon).
        val rails = listOf(0.26f to 0.68f, 0.50f to 0.32f, 0.74f to 0.60f)
        for ((y, knobX) in rails) {
            drawLine(
                color, Offset(w * 0.08f, h * y), Offset(w * 0.92f, h * y),
                strokeWidth = 1.8f,
            )
            drawCircle(color, radius = w * 0.13f, center = Offset(w * knobX, h * y))
            drawCircle(Color.White, radius = w * 0.055f, center = Offset(w * knobX, h * y))
        }
    }
}

@Composable
private fun InfoGlyph(color: Color, sizeDp: Int) {
    Canvas(Modifier.size(sizeDp.dp)) {
        val r = size.width * 0.44f
        drawCircle(
            color, radius = r, center = center,
            style = Stroke(width = 1.7f),
        )
        drawCircle(
            color, radius = size.width * 0.055f,
            center = Offset(center.x, center.y - r * 0.42f),
        )
        drawLine(
            color,
            Offset(center.x, center.y - r * 0.08f),
            Offset(center.x, center.y + r * 0.48f),
            strokeWidth = 1.9f,
        )
    }
}

/**
 * Rule editor drawer: overlays the right side of the window over a
 * translucent grey-blue scrim, never squeezing the page layout.
 * Switches edit a local draft; 保存规则 commits it through
 * [onSave], cancel / close / Esc / scrim discard it (with a
 * confirm when the draft is dirty). Opening or closing the drawer
 * never changes the split mode.
 */
@Composable
internal fun SplitRuleDrawer(
    settings: SplitSettings,
    onSave: (SplitSettings) -> Unit,
    onDismiss: () -> Unit,
    // Render fixtures start already open; real opens slide in.
    animateIn: Boolean = true,
) {
    var draft by remember { mutableStateOf(settings) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val progress = remember { Animatable(if (animateIn) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (animateIn) progress.animateTo(1f, tween(240))
    }
    LaunchedEffect(closing) {
        if (closing) {
            progress.animateTo(0f, tween(220))
            onDismiss()
        }
    }
    val dirty = draft != settings
    val requestClose: () -> Unit = {
        if (dirty && !closing) confirmDiscard = true else closing = true
    }
    val drawerFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { drawerFocus.requestFocus() }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    event.key == Key.Escape
                ) {
                    if (confirmDiscard) confirmDiscard = false
                    else requestClose()
                    true
                } else {
                    false
                }
            },
    ) {
        val drawerWidth = ruleDrawerWidthDp(maxWidth.value.roundToInt()).dp
        val drawerWidthPx = with(LocalDensity.current) { drawerWidth.toPx() }
        // Scrim: dims the page and blocks click-through; a click
        // asks to close (dirty drafts still get the confirm).
        Box(
            Modifier.fillMaxSize()
                .background(
                    Color(0xFF5B6B82).copy(alpha = 0.20f * progress.value),
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { requestClose() },
        )
        Column(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                .width(drawerWidth)
                .offset {
                    IntOffset(
                        ((1f - progress.value) * drawerWidthPx).roundToInt(),
                        0,
                    )
                }
                .softShadow(
                    RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                )
                .clip(RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                .background(Color.White)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { }
                .focusRequester(drawerFocus)
                .focusable(),
        ) {
            // Header: sliders + title, close, match-order note.
            Row(
                Modifier.fillMaxWidth().padding(
                    start = 24.dp, end = 16.dp, top = 20.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SlidersGlyph(FlinkColors.Brand, 22)
                Spacer(Modifier.width(10.dp))
                Text(
                    tr("分流规则", "Split rules"),
                    style = FlinkType.Metric, color = FlinkColors.Ink,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier.clip(CircleShape)
                        .clickable { requestClose() }
                        .semantics {
                            contentDescription = tr("关闭", "Close")
                        }
                        .padding(8.dp),
                ) {
                    Canvas(Modifier.size(16.dp)) {
                        val c = FlinkColors.Secondary
                        drawLine(
                            c, Offset(size.width * 0.18f, size.height * 0.18f),
                            Offset(size.width * 0.82f, size.height * 0.82f),
                            strokeWidth = 1.9f,
                        )
                        drawLine(
                            c, Offset(size.width * 0.82f, size.height * 0.18f),
                            Offset(size.width * 0.18f, size.height * 0.82f),
                            strokeWidth = 1.9f,
                        )
                    }
                }
            }
            Text(
                tr(
                    "按顺序匹配，首条命中的规则生效。",
                    "Matched in order; the first hit wins.",
                ),
                style = FlinkType.Body, color = FlinkColors.Secondary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                    .height(1.dp).background(FlinkColors.RowDivider),
            )
            if (settings.mode == SplitMode.GLOBAL) {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(start = 24.dp, end = 24.dp, top = 14.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFFFFF4E0))
                        .border(1.dp, Color(0xFFF2D8A7), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        tr(
                            "当前为全局模式，这些规则暂不应用；切到规则或自动分流后生效。",
                            "Global mode is on, so these rules are not applied yet. They take effect in Rules or Auto split mode.",
                        ),
                        style = FlinkType.Small, color = Color(0xFF8A5A00),
                    )
                }
            }
            // Rule groups in engine order, from the real settings.
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp),
            ) {
                val groups = splitRuleGroups(draft)
                groups.forEachIndexed { index, group ->
                    if (index > 0) {
                        Box(
                            Modifier.fillMaxWidth().height(1.dp)
                                .background(FlinkColors.RowDivider),
                        )
                    }
                    val (label, detail, count) = when (group.id) {
                        "domestic" -> Triple(
                            tr("国内域名与服务", "Domestic domains & services"),
                            tr("微信、支付宝、淘宝等", "WeChat, Alipay, Taobao…"),
                            tr(
                                "${group.ruleIds.size} 条规则",
                                "${group.ruleIds.size} rules",
                            ),
                        )
                        "proxy-services" -> Triple(
                            "Google · YouTube · ChatGPT",
                            tr("国外常用服务", "Common overseas services"),
                            tr(
                                "${group.ruleIds.size} 条规则",
                                "${group.ruleIds.size} rules",
                            ),
                        )
                        "lan" -> Triple(
                            tr("局域网", "Local network"),
                            tr("本机与局域网设备", "This device and LAN devices"),
                            tr(
                                "${group.ruleIds.size} 个网段",
                                "${group.ruleIds.size} ranges",
                            ),
                        )
                        "geoip-cn" -> Triple(
                            tr("国内 IP 段", "Domestic IP ranges"),
                            tr(
                                "需 GeoIP 数据，暂不可开启",
                                "Needs GeoIP data, cannot be turned on yet",
                            ),
                            tr(
                                "${group.ruleIds.size} 条规则",
                                "${group.ruleIds.size} rules",
                            ),
                        )
                        else -> Triple(
                            tr("自定义规则", "Custom rules"),
                            tr("手动添加的规则", "Rules added manually"),
                            tr(
                                "${group.ruleIds.size} 条规则",
                                "${group.ruleIds.size} rules",
                            ),
                        )
                    }
                    SplitRuleDrawerRow(
                        index = index + 1,
                        label = label,
                        detail = detail,
                        action = group.action,
                        count = count,
                        checked = group.enabled,
                        // GeoIP can only be switched off, never on,
                        // until geo data is staged in the package.
                        switchEnabled = group.canTurnOn || group.enabled,
                    ) { enabled ->
                        draft = withSplitRuleGroupEnabled(draft, group.id, enabled)
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(1.dp)
                        .background(FlinkColors.RowDivider),
                )
                // Fallback row: switch on = via node, off = direct.
                SplitRuleDrawerRow(
                    index = groups.size + 1,
                    label = tr("其余流量（兜底）", "Everything else (fallback)"),
                    detail = tr(
                        "未命中以上规则的流量",
                        "Traffic no rule above matched",
                    ),
                    action = draft.fallbackAction,
                    count = "",
                    checked = draft.fallbackAction == RuleAction.PROXY,
                    switchEnabled = true,
                ) { viaNode ->
                    draft = draft.copy(
                        fallbackAction = if (viaNode) {
                            RuleAction.PROXY
                        } else {
                            RuleAction.DIRECT
                        },
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                InfoGlyph(FlinkColors.Brand, 17)
                Spacer(Modifier.width(8.dp))
                Text(
                    tr(
                        "自动分流也会优先使用已启用的规则。",
                        "Auto split also uses the enabled rules first.",
                    ),
                    style = FlinkType.Body, color = FlinkColors.Secondary,
                )
            }
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                    .height(1.dp).background(FlinkColors.RowDivider),
            )
            Row(
                Modifier.fillMaxWidth().padding(
                    horizontal = 24.dp, vertical = 16.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = requestClose,
                    modifier = Modifier.width(118.dp).height(46.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, FlinkColors.ControlBorder),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = FlinkColors.BodyDark,
                    ),
                ) {
                    Text(
                        tr("取消", "Cancel"),
                        style = FlinkType.SmallButton,
                        color = FlinkColors.BodyDark,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = {
                        onSave(draft)
                        closing = true
                    },
                    modifier = Modifier.width(150.dp).height(46.dp),
                    shape = RoundedCornerShape(10.dp),
                    elevation = flatButtonElevation(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlinkColors.Brand,
                    ),
                ) {
                    Text(
                        tr("保存规则", "Save rules"),
                        style = FlinkType.Button, color = Color.White,
                    )
                }
            }
        }
        if (confirmDiscard) {
            Box(
                Modifier.fillMaxSize()
                    .background(Color(0xFF5B6B82).copy(alpha = 0.28f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { confirmDiscard = false },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.width(340.dp)
                        .softShadow(RoundedCornerShape(16.dp))
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(16.dp))
                        .clickable(
                            interactionSource = remember {
                                MutableInteractionSource()
                            },
                            indication = null,
                        ) { }
                        .padding(24.dp),
                ) {
                    Text(
                        tr("放弃未保存的修改？", "Discard unsaved changes?"),
                        style = FlinkType.SectionSmall, color = FlinkColors.Ink,
                    )
                    Text(
                        tr(
                            "规则开关的修改还没有保存，关闭后将恢复为保存前的设置。",
                            "Your rule changes are not saved yet. Closing restores the saved settings.",
                        ),
                        style = FlinkType.Small, color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { confirmDiscard = false },
                            modifier = Modifier.height(42.dp),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                1.dp, FlinkColors.ControlBorder,
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = FlinkColors.BodyDark,
                            ),
                        ) {
                            Text(
                                tr("继续编辑", "Keep editing"),
                                style = FlinkType.SmallButton,
                                color = FlinkColors.BodyDark,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Button(
                            onClick = {
                                confirmDiscard = false
                                closing = true
                            },
                            modifier = Modifier.height(42.dp),
                            shape = RoundedCornerShape(10.dp),
                            elevation = flatButtonElevation(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FlinkColors.Brand,
                            ),
                        ) {
                            Text(
                                tr("放弃修改", "Discard"),
                                style = FlinkType.SmallButton, color = Color.White,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SplitRuleDrawerRow(
    index: Int,
    label: String,
    detail: String,
    action: RuleAction,
    count: String,
    checked: Boolean,
    switchEnabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(26.dp).clip(CircleShape)
                .background(FlinkColors.SelectedBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                index.toString(), style = FlinkType.CaptionStrong,
                color = FlinkColors.Brand,
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label, style = FlinkType.RowTitleStrong,
                color = FlinkColors.Ink, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotEmpty()) {
                Text(
                    detail, style = FlinkType.Small,
                    color = FlinkColors.Secondary, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Row(
                Modifier.padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val direct = action == RuleAction.DIRECT
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(
                            if (direct) Color(0xFFE3F5EC)
                            else FlinkColors.SelectedBg,
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        if (direct) {
                            tr("直连", "Direct")
                        } else {
                            tr("走节点", "Via node")
                        },
                        style = FlinkType.CaptionStrong,
                        color = if (direct) {
                            FlinkColors.ConnectedText
                        } else {
                            FlinkColors.Brand
                        },
                    )
                }
                if (count.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        count, style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                    )
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        FlinkSwitch(checked = checked, enabled = switchEnabled, onChange = onChange)
    }
}

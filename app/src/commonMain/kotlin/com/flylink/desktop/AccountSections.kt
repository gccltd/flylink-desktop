package com.flylink.desktop

// Account-center sections (v0.1.15, Yi 2026-12-23 concept):
// blue/white divider hierarchy, NOT card-based. Identity with
// real sync state, one horizontal plan row (remaining / total /
// remaining-percent kept strictly distinct), six light web-service
// rows in two columns, and a bottom status strip that only ever
// shows real data. Unknown / unlimited / unmeasured values render
// as honest text, never as a fake figure, bar, or device count.

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc
import com.flylink.shared.core.account.maskEmail

/**
 * Account-page design tokens (v0.1.15 concept). Scoped to the
 * account page so the rest of the client keeps its palette;
 * dark mode swaps to readable equivalents of the same hues.
 */
internal object AccountTokens {
    private fun pick(light: Color, dark: Color): Color =
        if (FlinkColors.isDark) dark else light

    val Primary: Color get() = pick(Color(0xFF286CF6), Color(0xFF72A9FF))
    val AuxBlue: Color get() = Color(0xFF72A9FF)
    val Text: Color get() = pick(Color(0xFF202938), Color(0xFFF2F6FC))
    val AuxText: Color get() = pick(Color(0xFF8993A3), Color(0xFFA9BCD4))
    val Divider: Color get() = pick(Color(0xFFE7ECF3), Color(0xFF22344F))
    val Success: Color get() = pick(Color(0xFF16A779), Color(0xFF2BD69B))
    val SuccessBg: Color get() = pick(Color(0xFFE6F6F0), Color(0xFF123B2E))
    val Danger: Color get() = pick(Color(0xFFD64545), Color(0xFFFF8A8A))
    val DangerBg: Color get() = pick(Color(0xFFFDECEC), Color(0xFF3A1D22))
    val TileBg: Color get() = pick(Color(0xFFEDF3FE), Color(0xFF1B2A44))
    val HoverBg: Color get() = pick(Color(0xFFEFF5FF), Color(0xFF16233A))
    val PressedBg: Color get() = pick(Color(0xFFDCE9FF), Color(0xFF1D3357))
    val TrackBg: Color get() = pick(Color(0xFFE7ECF3), Color(0xFF22344F))

    /** Small controls / tiles. */
    val RadiusSmall = 6.dp

    /** Rows / buttons. */
    val RadiusRow = 8.dp
}

/** Hairline divider in the account token colour. */
@Composable
internal fun AccountDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(AccountTokens.Divider))
}

/**
 * The four honest sync states, derived only from real controller
 * fields: an in-flight sync, a sync failure error (the controller
 * prefixes those 同步失败 / 节点同步失败）, a completed sync time,
 * or never synced. Other errors never masquerade as sync failure.
 */
internal enum class AccountSyncState { SYNCING, SYNCED, FAILED, NEVER }

internal fun accountSyncState(
    syncing: Boolean,
    error: String?,
    lastSyncEpochMs: Long?,
): AccountSyncState = when {
    syncing -> AccountSyncState.SYNCING
    error != null && "同步失败" in error -> AccountSyncState.FAILED
    lastSyncEpochMs != null -> AccountSyncState.SYNCED
    else -> AccountSyncState.NEVER
}

/**
 * Remaining-traffic fraction for the progress bars shared by the
 * home float and the account page (same source, same format).
 * Null when there is no honest figure: unlimited, unknown
 * remaining/total, or a zero total — callers then show text only,
 * never a fake full/empty bar. Result is clamped to 0..1.
 */
internal fun remainingFraction(
    remainingBytes: Long?,
    totalBytes: Long?,
    unlimited: Boolean,
): Float? {
    if (unlimited) return null
    val remaining = remainingBytes ?: return null
    val total = totalBytes ?: return null
    if (total <= 0) return null
    return (remaining.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

/** One-decimal percent label, e.g. 94.89/200 -> "47.4%". */
internal fun remainingPercentLabel(fraction: Float): String {
    val tenths = kotlin.math.round(fraction.coerceIn(0f, 1f) * 1000).toInt()
    return "${tenths / 10}.${tenths % 10}%"
}


/** "2026-12-23 14:30" (UTC, same basis as formatDateUtc). */
internal fun formatSyncTimeUtc(epochMs: Long): String {
    val minutesOfDay = ((epochMs / 60_000L) % 1_440L + 1_440L) % 1_440L
    val hh = (minutesOfDay / 60).toString().padStart(2, '0')
    val mm = (minutesOfDay % 60).toString().padStart(2, '0')
    return formatDateUtc(epochMs) + " " + hh + ":" + mm
}

/** Thin remaining-traffic bar (concept: blue fill on light track). */
@Composable
internal fun RemainingBar(fraction: Float, heightDp: Int = 8) {
    Box(
        Modifier.fillMaxWidth().height(heightDp.dp)
            .clip(RoundedCornerShape((heightDp / 2).dp))
            .background(AccountTokens.TrackBg),
    ) {
        Box(
            Modifier.fillMaxWidth(fraction).height(heightDp.dp)
                .clip(RoundedCornerShape((heightDp / 2).dp))
                .background(
                    Brush.horizontalGradient(
                        listOf(AccountTokens.Primary, AccountTokens.AuxBlue),
                    ),
                ),
        )
    }
}

@Composable
private fun SyncBadge(state: AccountSyncState) {
    val (label, fg, bg) = when (state) {
        AccountSyncState.SYNCED -> Triple(
            tr("已同步", "Synced"), AccountTokens.Success, AccountTokens.SuccessBg,
        )
        AccountSyncState.SYNCING -> Triple(
            tr("同步中", "Syncing"), AccountTokens.Primary, AccountTokens.TileBg,
        )
        AccountSyncState.FAILED -> Triple(
            tr("同步失败", "Sync failed"), AccountTokens.Danger, AccountTokens.DangerBg,
        )
        AccountSyncState.NEVER -> Triple(
            tr("未同步", "Not synced"), AccountTokens.AuxText, AccountTokens.TileBg,
        )
    }
    Row(
        Modifier.clip(RoundedCornerShape(999.dp)).background(bg)
            .padding(horizontal = 9.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state == AccountSyncState.SYNCED) {
            FlinkIconGlyph(FlinkIcon.CircleCheck, 13, fg)
            Spacer(Modifier.width(4.dp))
        } else {
            Box(Modifier.size(6.dp).clip(CircleShape).background(fg))
            Spacer(Modifier.width(5.dp))
        }
        Text(label, style = FlinkType.AccountCaption, color = fg)
    }
}

/**
 * Identity row: avatar initial, masked email as the primary line
 * (long addresses ellipsize, never push the sync button out),
 * sync badge, personal-account + last-sync sublines, and the
 * outlined sync pill on the right.
 */
@Composable
internal fun AccountIdentitySection(
    email: String?,
    syncState: AccountSyncState,
    lastSyncEpochMs: Long?,
    onSync: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(64.dp).clip(CircleShape)
                .background(AccountTokens.TileBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                email?.firstOrNull()?.uppercase() ?: "F",
                color = AccountTokens.Primary,
                style = FlinkType.AvatarInitial,
            )
        }
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    email?.let { maskEmail(it) } ?: tr("已登录", "Signed in"),
                    style = FlinkType.Section,
                    color = AccountTokens.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(10.dp))
                SyncBadge(syncState)
            }
            Text(
                tr("个人账户", "Personal account"),
                style = FlinkType.AccountBody,
                color = AccountTokens.AuxText,
                modifier = Modifier.padding(top = 3.dp),
            )
            Row(
                Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlinkIconGlyph(FlinkIcon.Clock, 13, AccountTokens.AuxText)
                Spacer(Modifier.width(5.dp))
                Text(
                    when {
                        syncState == AccountSyncState.SYNCING ->
                            tr("正在同步账户数据…", "Syncing account data…")
                        syncState == AccountSyncState.FAILED ->
                            tr(
                                "上次同步失败，请点右侧「同步」重试",
                                "Last sync failed; tap Sync to retry",
                            )
                        lastSyncEpochMs != null ->
                            tr("最近同步：", "Last sync: ") +
                                formatSyncTimeUtc(lastSyncEpochMs)
                        else -> tr("尚未同步", "Not synced yet")
                    },
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.AuxText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(16.dp))
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val pressed by interaction.collectIsPressedAsState()
        val syncing = syncState == AccountSyncState.SYNCING
        Row(
            Modifier.height(38.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(
                    when {
                        pressed && !syncing -> AccountTokens.PressedBg
                        hovered && !syncing -> AccountTokens.HoverBg
                        else -> Color.Transparent
                    },
                )
                .border(
                    1.dp,
                    if (syncing) AccountTokens.Divider else AccountTokens.AuxBlue,
                    RoundedCornerShape(999.dp),
                )
                .hoverable(interaction, enabled = !syncing)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = !syncing,
                ) { onSync() }
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlinkIconGlyph(
                FlinkIcon.RefreshCw, 15,
                if (syncing) AccountTokens.AuxText else AccountTokens.Primary,
            )
            Spacer(Modifier.width(7.dp))
            Text(
                if (syncing) tr("同步中…", "Syncing…") else tr("同步", "Sync"),
                style = FlinkType.AccountBodyStrong,
                color = if (syncing) AccountTokens.AuxText else AccountTokens.Primary,
            )
        }
    }
}

/**
 * 我的套餐 block (concept): title + real status badge, then one
 * horizontal row — remaining value (big) with its total in the
 * label, remaining-percent above the bar, expiry date, and the
 * buy/renew pill. Remaining, total and percent are three
 * separately labelled figures; no data means no invented figure.
 */
@Composable
internal fun PlanSummarySection(
    subscription: SubscriptionSnapshot?,
    onOpenPortal: (PortalDestination) -> Unit = {},
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("我的套餐", "My plan"),
                style = FlinkType.Section, color = AccountTokens.Text,
            )
            if (subscription != null &&
                subscription.state != PlanState.NONE &&
                subscription.state != PlanState.UNKNOWN
            ) {
                Spacer(Modifier.width(12.dp))
                val active = subscription.state == PlanState.ACTIVE
                Row(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(
                            if (active) AccountTokens.SuccessBg
                            else AccountTokens.TileBg,
                        )
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape).background(
                            if (active) AccountTokens.Success
                            else AccountTokens.AuxText,
                        ),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        subscription.state.localizedLabel(),
                        style = FlinkType.AccountCaption,
                        color = if (active) AccountTokens.Success
                        else AccountTokens.AuxText,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            subscription?.planLabel?.let {
                Text(
                    it, style = FlinkType.AccountBody,
                    color = AccountTokens.AuxText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        when {
            subscription == null -> Text(
                tr("正在同步订阅信息…", "Syncing subscription…"),
                style = FlinkType.AccountBody, color = AccountTokens.AuxText,
            )
            subscription.state == PlanState.NONE -> Text(
                tr(
                    "暂无套餐。在网页版用户中心开通后，点上方「同步」即可看到订阅和节点。",
                    "No plan yet. Get one in the web user center, then tap Sync above.",
                ),
                style = FlinkType.AccountBody, color = AccountTokens.AuxText,
            )
            subscription.state == PlanState.UNKNOWN -> Text(
                tr(
                    "套餐状态暂时无法确认，请稍后点「同步」重试；确认前请勿重复购买。",
                    "Plan status cannot be confirmed yet. Tap Sync later; do not buy again before confirming.",
                ),
                style = FlinkType.AccountBody, color = AccountTokens.AuxText,
            )
            else -> PlanRow(subscription, onOpenPortal)
        }
    }
}

@Composable
private fun PlanRow(
    subscription: SubscriptionSnapshot,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    val fraction = remainingFraction(
        subscription.remainingBytes,
        subscription.totalBytes,
        subscription.unlimited,
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 640.dp
        if (wide) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.width(210.dp)) {
                    Text(
                        if (subscription.unlimited) {
                            tr("不限量", "Unlimited")
                        } else {
                            formatBytes(subscription.remainingBytes)
                        },
                        style = FlinkType.AccountPlanValue,
                        color = AccountTokens.Primary,
                        maxLines = 1,
                    )
                    Text(
                        when {
                            subscription.unlimited ->
                                tr("剩余可用流量", "Remaining data") +
                                    (subscription.usedBytes?.let {
                                        tr(" · 已用 ", " · Used ") + formatBytes(it)
                                    } ?: "")
                            subscription.totalBytes != null ->
                                tr("剩余可用流量 / 总流量 ", "Remaining / total ") +
                                    formatBytes(subscription.totalBytes)
                            else -> tr("剩余可用流量", "Remaining data")
                        },
                        style = FlinkType.AccountCaption,
                        color = AccountTokens.AuxText,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Spacer(Modifier.width(24.dp))
                Column(Modifier.weight(1f)) {
                    if (fraction != null) {
                        Row(Modifier.fillMaxWidth()) {
                            Text(
                                tr("剩余比例", "Remaining"),
                                style = FlinkType.AccountCaption,
                                color = AccountTokens.AuxText,
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                remainingPercentLabel(fraction),
                                style = FlinkType.Section,
                                color = AccountTokens.Text,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        RemainingBar(fraction, heightDp = 8)
                    } else if (!subscription.unlimited) {
                        Text(
                            tr(
                                "用量暂无数据（服务器尚未统计），不代表已用 0。",
                                "No usage data yet (server has not measured); not zero usage.",
                            ),
                            style = FlinkType.AccountCaption,
                            color = AccountTokens.AuxText,
                        )
                    }
                }
                Spacer(Modifier.width(24.dp))
                Box(
                    Modifier.width(1.dp).height(56.dp)
                        .background(AccountTokens.Divider),
                )
                Spacer(Modifier.width(24.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FlinkIconGlyph(FlinkIcon.Clock, 18, AccountTokens.Primary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            subscription.validUntilEpochMs?.let { formatDateUtc(it) }
                                ?: tr("暂无数据", "No data"),
                            style = FlinkType.Section,
                            color = AccountTokens.Text,
                            maxLines = 1,
                        )
                    }
                    Text(
                        tr("套餐到期时间", "Plan expiry"),
                        style = FlinkType.AccountCaption,
                        color = AccountTokens.AuxText,
                        modifier = Modifier.padding(top = 4.dp, start = 26.dp),
                    )
                }
                Spacer(Modifier.width(20.dp))
                BuyRenewButton(onOpenPortal)
            }
        } else {
            // Narrow window: same figures, stacked; nothing shrinks
            // into overlap and the expiry/button stay reachable.
            Column {
                Text(
                    if (subscription.unlimited) {
                        tr("不限量", "Unlimited")
                    } else {
                        formatBytes(subscription.remainingBytes)
                    },
                    style = FlinkType.AccountPlanValue,
                    color = AccountTokens.Primary,
                )
                Text(
                    when {
                        subscription.unlimited ->
                            tr("剩余可用流量", "Remaining data")
                        subscription.totalBytes != null ->
                            tr("剩余可用流量 / 总流量 ", "Remaining / total ") +
                                formatBytes(subscription.totalBytes)
                        else -> tr("剩余可用流量", "Remaining data")
                    },
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.AuxText,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (fraction != null) {
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            tr("剩余比例", "Remaining"),
                            style = FlinkType.AccountCaption,
                            color = AccountTokens.AuxText,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            remainingPercentLabel(fraction),
                            style = FlinkType.Section,
                            color = AccountTokens.Text,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    RemainingBar(fraction, heightDp = 8)
                }
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            subscription.validUntilEpochMs?.let { formatDateUtc(it) }
                                ?: tr("暂无数据", "No data"),
                            style = FlinkType.Section,
                            color = AccountTokens.Text,
                        )
                        Text(
                            tr("套餐到期时间", "Plan expiry"),
                            style = FlinkType.AccountCaption,
                            color = AccountTokens.AuxText,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    BuyRenewButton(onOpenPortal)
                }
            }
        }
    }
    val extras = listOfNotNull(
        subscription.maxDevices?.let {
            tr("最多设备：", "Max devices: ") + it + tr(" 台", "")
        },
        subscription.usageUpdatedAtEpochMs?.let {
            tr("用量更新：", "Usage updated: ") + formatDateUtc(it)
        },
    )
    if (extras.isNotEmpty()) {
        Text(
            extras.joinToString(" · "),
            style = FlinkType.AccountCaption,
            color = AccountTokens.AuxText,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

@Composable
private fun BuyRenewButton(onOpenPortal: (PortalDestination) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    Row(
        Modifier.height(42.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    pressed -> Color(0xFF1D56C9)
                    hovered -> Color(0xFF3D7BF7)
                    else -> AccountTokens.Primary
                },
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null) {
                onOpenPortal(PortalDestination.PURCHASE_OR_RENEW)
            }
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tr("购买与续费", "Buy & renew"),
            style = FlinkType.AccountBodyStrong, color = Color.White,
        )
        Spacer(Modifier.width(6.dp))
        FlinkIconGlyph(FlinkIcon.ChevronRight, 16, Color.White)
    }
}

private data class WebServiceEntry(
    val icon: FlinkIcon,
    val title: String,
    val subtitle: String,
    val destination: PortalDestination,
)

/**
 * 网页服务 block: six real Portal destinations, two columns by
 * three rows in concept order （购买与续费/礼品卡， 钱包充值/
 * 邀请好友， 我的订单/账户安全）. Light list rows with hairline
 * dividers — no cards, no shadow; hover is a pale-blue wash and
 * pressed a deeper wash. Narrow widths stack to one column.
 */
@Composable
internal fun WebServicesSection(
    twoColumns: Boolean,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    val entries = listOf(
        WebServiceEntry(
            FlinkIcon.Package, tr("购买与续费", "Buy & renew"),
            tr("套餐管理及服务续费", "Plan management & renewal"),
            PortalDestination.PURCHASE_OR_RENEW,
        ),
        WebServiceEntry(
            FlinkIcon.Gift, tr("礼品卡", "Gift cards"),
            tr("兑换和管理礼品卡", "Redeem & manage gift cards"),
            PortalDestination.GIFT_CARD,
        ),
        WebServiceEntry(
            FlinkIcon.Wallet, tr("钱包充值", "Wallet top-up"),
            tr("账户余额管理", "Account balance"),
            PortalDestination.RECHARGE,
        ),
        WebServiceEntry(
            FlinkIcon.UserPlus, tr("邀请好友", "Invite friends"),
            tr("邀请奖励与推广", "Invite rewards"),
            PortalDestination.REFERRAL,
        ),
        WebServiceEntry(
            FlinkIcon.ReceiptText, tr("我的订单", "My orders"),
            tr("查看历史订单和支付记录", "Orders & payment history"),
            PortalDestination.ORDERS,
        ),
        WebServiceEntry(
            FlinkIcon.ShieldCheck, tr("账户安全", "Account security"),
            tr("登录和安全设置", "Sign-in & security settings"),
            PortalDestination.ACCOUNT_SECURITY,
        ),
    )
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlinkIconGlyph(FlinkIcon.Canvas, 18, AccountTokens.Text)
            Spacer(Modifier.width(8.dp))
            Text(
                tr("网页服务", "Web services"),
                style = FlinkType.Section, color = AccountTokens.Text,
            )
            Spacer(Modifier.weight(1f))
            Text(
                tr("将在默认浏览器中打开", "Opens in your default browser"),
                style = FlinkType.AccountCaption, color = AccountTokens.AuxText,
            )
        }
        Spacer(Modifier.height(8.dp))
        if (twoColumns) {
            // Concept order is row-major: left column 购买/钱包/订单，
            // right column 礼品卡/邀请/账户安全.
            for (row in 0 until 3) {
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.weight(1f)) {
                        WebServiceRow(entries[row * 2], onOpenPortal)
                    }
                    Spacer(Modifier.width(28.dp))
                    Box(Modifier.weight(1f)) {
                        WebServiceRow(entries[row * 2 + 1], onOpenPortal)
                    }
                }
                if (row < 2) AccountDivider()
            }
        } else {
            entries.forEachIndexed { index, entry ->
                WebServiceRow(entry, onOpenPortal)
                if (index < entries.lastIndex) AccountDivider()
            }
        }
    }
}

@Composable
private fun WebServiceRow(
    entry: WebServiceEntry,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    // Light list row: hover pale-blue wash, pressed deeper wash,
    // radius 8, no shadow and no card shell (v0.1.15 concept).
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val washAlpha by animateFloatAsState(
        targetValue = when {
            pressed -> 1f
            hovered -> 0.7f
            else -> 0f
        },
        animationSpec = tween(100),
        label = "webServiceHover",
    )
    val wash = if (pressed) AccountTokens.PressedBg else AccountTokens.HoverBg
    Row(
        Modifier.fillMaxWidth().height(58.dp)
            .clip(RoundedCornerShape(AccountTokens.RadiusRow))
            .background(wash.copy(alpha = washAlpha))
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null) {
                onOpenPortal(entry.destination)
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(38.dp)
                .clip(RoundedCornerShape(AccountTokens.RadiusRow))
                .background(AccountTokens.TileBg),
            contentAlignment = Alignment.Center,
        ) {
            FlinkIconGlyph(entry.icon, 20, AccountTokens.Primary)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.title,
                style = FlinkType.AccountBodyStrong,
                color = AccountTokens.Text,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                entry.subtitle,
                style = FlinkType.AccountCaption,
                color = AccountTokens.AuxText,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        FlinkIconGlyph(
            FlinkIcon.ArrowUpRight, 16,
            if (hovered || pressed) AccountTokens.Primary
            else AccountTokens.AuxText,
        )
    }
}

/**
 * Bottom status strip (concept): account service state, data
 * sync, device management — three divider-separated segments
 * showing only real values. The server gives a device *limit*,
 * not a bound-device count, so no "1 / 1" is ever invented.
 */
@Composable
internal fun AccountStatusSection(
    subscription: SubscriptionSnapshot?,
    syncState: AccountSyncState,
    lastSyncEpochMs: Long?,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1.15f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlinkIconGlyph(
                FlinkIcon.ShieldCheck, 24,
                if (subscription?.state == PlanState.ACTIVE) {
                    AccountTokens.Success
                } else {
                    AccountTokens.AuxText
                },
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    tr("账户服务状态", "Account service"),
                    style = FlinkType.AccountBodyStrong,
                    color = AccountTokens.Text,
                )
                Text(
                    when {
                        subscription == null ->
                            tr("正在同步…", "Syncing…")
                        subscription.state == PlanState.NONE ->
                            tr("暂无套餐", "No plan")
                        subscription.state == PlanState.UNKNOWN ->
                            tr("状态暂时无法确认", "Status unconfirmed")
                        else -> subscription.state.localizedLabel()
                    },
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.AuxText,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        StatusDivider()
        Row(
            Modifier.weight(1f).padding(start = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlinkIconGlyph(FlinkIcon.RefreshCw, 22, AccountTokens.Primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    tr("数据同步", "Data sync"),
                    style = FlinkType.AccountBodyStrong,
                    color = AccountTokens.Text,
                )
                Text(
                    when {
                        syncState == AccountSyncState.SYNCING ->
                            tr("正在同步账户数据", "Syncing account data")
                        syncState == AccountSyncState.FAILED ->
                            tr("同步失败，请重试", "Sync failed; retry")
                        lastSyncEpochMs != null ->
                            tr("账户数据已同步 · ", "Synced · ") +
                                formatSyncTimeUtc(lastSyncEpochMs)
                        else -> tr("尚未同步", "Not synced yet")
                    },
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.AuxText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (syncState == AccountSyncState.SYNCED) {
                Spacer(Modifier.width(10.dp))
                Text(
                    tr("正常", "OK"),
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.Success,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(AccountTokens.SuccessBg)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        StatusDivider()
        Row(
            Modifier.weight(1f).padding(start = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlinkIconGlyph(FlinkIcon.Monitor, 22, AccountTokens.Primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    tr("设备管理", "Devices"),
                    style = FlinkType.AccountBodyStrong,
                    color = AccountTokens.Text,
                )
                Text(
                    subscription?.maxDevices?.let {
                        tr("最多可绑定 ", "Up to ") + it +
                            tr(" 台设备", " devices")
                    } ?: tr("暂无设备数据", "No device data"),
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.AuxText,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            subscription?.maxDevices?.let {
                Spacer(Modifier.width(10.dp))
                Text(
                    tr("上限 ", "Max ") + it,
                    style = FlinkType.AccountCaption,
                    color = AccountTokens.Primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(AccountTokens.TileBg)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusDivider() {
    Box(
        Modifier.width(1.dp).height(44.dp)
            .background(AccountTokens.Divider),
    )
}

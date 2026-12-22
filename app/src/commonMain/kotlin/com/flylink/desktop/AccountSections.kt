package com.flylink.desktop

// Account-center sections (concept 02, Yi 2026-12-22): white
// integrated single page — plan summary with one progress bar and
// the six web-service rows. Data is always the real server
// snapshot or an honest empty state; unknown / unlimited /
// unmeasured usage never renders as a fake figure or full bar.

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc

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

/** Thin remaining-traffic bar (concept: blue fill on light track). */
@Composable
internal fun RemainingBar(fraction: Float, heightDp: Int = 8) {
    Box(
        Modifier.fillMaxWidth().height(heightDp.dp)
            .clip(RoundedCornerShape((heightDp / 2).dp))
            .background(FlinkColors.RowDivider),
    ) {
        Box(
            Modifier.fillMaxWidth(fraction).height(heightDp.dp)
                .clip(RoundedCornerShape((heightDp / 2).dp))
                .background(
                    Brush.horizontalGradient(
                        listOf(FlinkColors.Brand, FlinkColors.BrandLight),
                    ),
                ),
        )
    }
}

/**
 * 我的套餐 block: title + real status badge, expiry on the right,
 * remaining/total + remaining percent, one progress bar. No ring,
 * no legend, no card shell (concept 02).
 */
@Composable
internal fun PlanSummarySection(subscription: SubscriptionSnapshot?) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("我的套餐", "My plan"), style = FlinkType.Section)
            if (subscription != null &&
                subscription.state != PlanState.NONE &&
                subscription.state != PlanState.UNKNOWN
            ) {
                Spacer(Modifier.width(12.dp))
                val active = subscription.state == PlanState.ACTIVE
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(
                            if (active) FlinkColors.ConnectedBadgeBg
                            else FlinkColors.RowDivider,
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape).background(
                            if (active) FlinkColors.ConnectedText
                            else FlinkColors.Placeholder,
                        ),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        subscription.state.localizedLabel(),
                        style = FlinkType.CaptionStrong,
                        color = if (active) FlinkColors.ConnectedText
                        else FlinkColors.Secondary,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (subscription != null &&
                subscription.state != PlanState.NONE &&
                subscription.state != PlanState.UNKNOWN
            ) {
                Text(
                    listOfNotNull(
                        subscription.planLabel,
                        subscription.validUntilEpochMs?.let {
                            formatDateUtc(it) + tr(" 到期", " expiry")
                        },
                    ).joinToString(" · "),
                    style = FlinkType.Body, color = FlinkColors.Secondary,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        when {
            subscription == null -> Text(
                tr("正在同步订阅信息…", "Syncing subscription…"),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
            subscription.state == PlanState.NONE -> Text(
                tr(
                    "暂无套餐。在网页版用户中心开通后，点上方「同步」即可看到订阅和节点。",
                    "No plan yet. Get one in the web user center, then tap Sync above.",
                ),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
            subscription.state == PlanState.UNKNOWN -> Text(
                tr(
                    "套餐状态暂时无法确认，请稍后点「同步」重试；确认前请勿重复购买。",
                    "Plan status cannot be confirmed yet. Tap Sync later; do not buy again before confirming.",
                ),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
            subscription.unlimited -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("剩余流量", "Remaining"),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(
                        tr("不限量", "Unlimited"),
                        style = FlinkType.PlanName, color = FlinkColors.Brand,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        tr("已用 ", "Used ") + formatBytes(subscription.usedBytes),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                    )
                }
            }
            else -> {
                val fraction = remainingFraction(
                    subscription.remainingBytes,
                    subscription.totalBytes,
                    unlimited = false,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("剩余流量", "Remaining"),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(
                        formatBytes(subscription.remainingBytes),
                        style = FlinkType.PlanName, color = FlinkColors.Brand,
                    )
                    if (subscription.totalBytes != null) {
                        Text(
                            " / " + formatBytes(subscription.totalBytes),
                            style = FlinkType.Body,
                            color = FlinkColors.Secondary,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (fraction != null) {
                        Text(
                            tr("剩余 ", "Remaining ") +
                                remainingPercentLabel(fraction),
                            style = FlinkType.Body,
                            color = FlinkColors.Secondary,
                        )
                    }
                }
                if (fraction != null) {
                    Spacer(Modifier.height(14.dp))
                    RemainingBar(fraction, heightDp = 10)
                } else {
                    Text(
                        tr(
                            "用量暂无数据（服务器尚未统计），不代表已用 0。",
                            "No usage data yet (server has not measured); not zero usage.",
                        ),
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                val extras = listOfNotNull(
                    subscription.maxDevices?.let {
                        tr("最多设备：", "Max devices: ") + it +
                            tr(" 台", "")
                    },
                    subscription.usageUpdatedAtEpochMs?.let {
                        tr("用量更新：", "Usage updated: ") + formatDateUtc(it)
                    },
                )
                if (extras.isNotEmpty()) {
                    Text(
                        extras.joinToString(" · "),
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
        }
    }
}

private enum class WebServiceIcon { Package, Gift, Wallet, Invite, Orders, Shield }

/**
 * 网页服务 block: six real Portal destinations, two columns by
 * three rows in concept order （购买与续费/礼品卡， 钱包充值/
 * 邀请好友， 我的订单/账户安全）. Whole row clickable, hairline
 * under each row, no cards. Narrow widths stack to one column.
 */
@Composable
internal fun WebServicesSection(
    twoColumns: Boolean,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    val entries = listOf(
        Triple(
            WebServiceIcon.Package,
            tr("购买与续费", "Buy & renew"),
            PortalDestination.PURCHASE_OR_RENEW,
        ),
        Triple(
            WebServiceIcon.Gift,
            tr("礼品卡", "Gift cards"),
            PortalDestination.GIFT_CARD,
        ),
        Triple(
            WebServiceIcon.Wallet,
            tr("钱包充值", "Wallet top-up"),
            PortalDestination.RECHARGE,
        ),
        Triple(
            WebServiceIcon.Invite,
            tr("邀请好友", "Invite friends"),
            PortalDestination.REFERRAL,
        ),
        Triple(
            WebServiceIcon.Orders,
            tr("我的订单", "My orders"),
            PortalDestination.ORDERS,
        ),
        Triple(
            WebServiceIcon.Shield,
            tr("账户安全", "Account security"),
            PortalDestination.ACCOUNT_SECURITY,
        ),
    )
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("网页服务", "Web services"), style = FlinkType.Section)
            Spacer(Modifier.weight(1f))
            Text(
                tr("将在默认浏览器中打开", "Opens in your default browser"),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
        }
        Spacer(Modifier.height(10.dp))
        if (twoColumns) {
            // Concept order is row-major: left column 购买/钱包/订单，
            // right column 礼品卡/邀请/账户安全.
            for (row in 0 until 3) {
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.weight(1f)) {
                        WebServiceRow(entries[row * 2], onOpenPortal)
                    }
                    Spacer(Modifier.width(56.dp))
                    Box(Modifier.weight(1f)) {
                        WebServiceRow(entries[row * 2 + 1], onOpenPortal)
                    }
                }
            }
        } else {
            entries.forEach { entry -> WebServiceRow(entry, onOpenPortal) }
        }
    }
}

@Composable
private fun WebServiceRow(
    entry: Triple<WebServiceIcon, String, PortalDestination>,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Column {
        Row(
            Modifier.fillMaxWidth().clickable { onOpenPortal(entry.third) }
                .padding(vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WebServiceIconGlyph(entry.first)
            Spacer(Modifier.width(16.dp))
            Text(entry.second, style = FlinkType.CardTitle)
            Spacer(Modifier.weight(1f))
            Text("↗", style = FlinkType.Body, color = FlinkColors.Placeholder)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.RowDivider))
    }
}

/** Blue line icons in one stroke style (concept 02). */
@Composable
private fun WebServiceIconGlyph(icon: WebServiceIcon) {
    Canvas(Modifier.size(26.dp)) {
        val w = size.width; val h = size.height
        val color = FlinkColors.Brand
        val stroke = Stroke(width = 2f)
        when (icon) {
            WebServiceIcon.Package -> {
                val box = Path().apply {
                    moveTo(w * 0.5f, h * 0.08f)
                    lineTo(w * 0.88f, h * 0.28f)
                    lineTo(w * 0.88f, h * 0.72f)
                    lineTo(w * 0.5f, h * 0.92f)
                    lineTo(w * 0.12f, h * 0.72f)
                    lineTo(w * 0.12f, h * 0.28f)
                    close()
                }
                drawPath(box, color, style = stroke)
                drawLine(color, Offset(w * 0.12f, h * 0.28f), Offset(w * 0.5f, h * 0.48f), strokeWidth = 2f)
                drawLine(color, Offset(w * 0.88f, h * 0.28f), Offset(w * 0.5f, h * 0.48f), strokeWidth = 2f)
                drawLine(color, Offset(w * 0.5f, h * 0.48f), Offset(w * 0.5f, h * 0.92f), strokeWidth = 2f)
            }
            WebServiceIcon.Gift -> {
                drawRect(
                    color,
                    topLeft = Offset(w * 0.14f, h * 0.34f),
                    size = Size(w * 0.72f, h * 0.18f), style = stroke,
                )
                drawRect(
                    color,
                    topLeft = Offset(w * 0.2f, h * 0.52f),
                    size = Size(w * 0.6f, h * 0.4f), style = stroke,
                )
                drawLine(color, Offset(w * 0.5f, h * 0.34f), Offset(w * 0.5f, h * 0.92f), strokeWidth = 2f)
                drawArc(
                    color, 180f, 180f, false,
                    topLeft = Offset(w * 0.26f, h * 0.12f),
                    size = Size(w * 0.22f, h * 0.24f), style = stroke,
                )
                drawArc(
                    color, 180f, 180f, false,
                    topLeft = Offset(w * 0.52f, h * 0.12f),
                    size = Size(w * 0.22f, h * 0.24f), style = stroke,
                )
            }
            WebServiceIcon.Wallet -> {
                drawRect(
                    color,
                    topLeft = Offset(w * 0.08f, h * 0.22f),
                    size = Size(w * 0.84f, h * 0.56f), style = stroke,
                )
                drawLine(color, Offset(w * 0.08f, h * 0.36f), Offset(w * 0.92f, h * 0.36f), strokeWidth = 2f)
                drawCircle(color, w * 0.06f, Offset(w * 0.76f, h * 0.58f))
            }
            WebServiceIcon.Invite -> {
                drawCircle(
                    color, w * 0.17f, Offset(w * 0.4f, h * 0.32f),
                    style = stroke,
                )
                drawArc(
                    color, 180f, 180f, false,
                    topLeft = Offset(w * 0.12f, h * 0.52f),
                    size = Size(w * 0.56f, h * 0.52f), style = stroke,
                )
                drawLine(color, Offset(w * 0.82f, h * 0.58f), Offset(w * 0.82f, h * 0.86f), strokeWidth = 2f)
                drawLine(color, Offset(w * 0.68f, h * 0.72f), Offset(w * 0.96f, h * 0.72f), strokeWidth = 2f)
            }
            WebServiceIcon.Orders -> {
                drawRect(
                    color,
                    topLeft = Offset(w * 0.2f, h * 0.08f),
                    size = Size(w * 0.6f, h * 0.84f), style = stroke,
                )
                listOf(0.34f, 0.52f, 0.7f).forEach { y ->
                    drawLine(
                        color,
                        Offset(w * 0.34f, h * y), Offset(w * 0.66f, h * y),
                        strokeWidth = 2f,
                    )
                }
            }
            WebServiceIcon.Shield -> {
                val shield = Path().apply {
                    moveTo(w * 0.5f, h * 0.06f)
                    lineTo(w * 0.86f, h * 0.2f)
                    cubicTo(w * 0.86f, h * 0.58f, w * 0.7f, h * 0.84f, w * 0.5f, h * 0.95f)
                    cubicTo(w * 0.3f, h * 0.84f, w * 0.14f, h * 0.58f, w * 0.14f, h * 0.2f)
                    close()
                }
                drawPath(shield, color, style = stroke)
                drawLine(color, Offset(w * 0.36f, h * 0.5f), Offset(w * 0.47f, h * 0.62f), strokeWidth = 2f)
                drawLine(color, Offset(w * 0.47f, h * 0.62f), Offset(w * 0.66f, h * 0.36f), strokeWidth = 2f)
            }
        }
    }
}

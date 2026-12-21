package com.flylink.desktop

// Subscription / user-center sections inside the concept account
// screen (App.kt). Data is always the real server snapshot or an
// honest empty state; the ring and legend draw only from real
// remaining/used/total bytes and disappear when they are unknown.

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc

@Composable
internal fun SubscriptionSection(
    subscription: SubscriptionSnapshot?,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("我的套餐", "My plan"), style = FlinkType.Section)
            Spacer(Modifier.weight(1f))
            Text(
                tr("管理套餐  ↗", "Manage plan  ↗"),
                style = FlinkType.Link, color = FlinkColors.Brand,
                modifier = Modifier.clickable {
                    onOpenPortal(PortalDestination.PURCHASE_OR_RENEW)
                }.padding(vertical = 6.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.RowDivider))
        Spacer(Modifier.height(20.dp))
        if (subscription == null) {
            Text(
                tr("正在同步订阅信息…", "Syncing subscription…"),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
            return@Column
        }
        when (subscription.state) {
            PlanState.NONE -> Text(
                tr(
                    "暂无套餐。购买后点“手动同步”即可看到订阅和节点。",
                    "No plan yet. After buying, tap Sync to see subscription and nodes.",
                ),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
            PlanState.UNKNOWN -> Text(
                tr(
                    "套餐状态暂时无法确认，请稍后手动同步；确认前请勿重复购买。",
                    "Plan status cannot be confirmed yet. Sync manually later; do not buy again before confirming.",
                ),
                style = FlinkType.Body, color = FlinkColors.Secondary,
            )
            else -> PlanDetails(subscription)
        }
    }
}

@Composable
private fun PlanDetails(subscription: SubscriptionSnapshot) {
    val remaining = subscription.remainingBytes
    val total = subscription.totalBytes
    val used = subscription.usedBytes
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    subscription.planLabel ?: tr("套餐", "Plan"),
                    style = FlinkType.Section.copy(fontSize = 21.sp, lineHeight = 27.sp),
                )
                Spacer(Modifier.width(14.dp))
                val active = subscription.state == PlanState.ACTIVE
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(
                            if (active) FlinkColors.ConnectedBadgeBg else FlinkColors.RowDivider,
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape).background(
                            if (active) FlinkColors.ConnectedText else FlinkColors.Placeholder,
                        ),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        subscription.state.localizedLabel(),
                        style = FlinkType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = if (active) FlinkColors.ConnectedText else FlinkColors.Secondary,
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(
                tr("到期日期：", "Expires: ") + formatDateUtc(subscription.validUntilEpochMs),
                style = FlinkType.Body, color = FlinkColors.BodyDark,
            )
            Text(
                tr("有效期：", "Valid: ") + formatDateUtc(subscription.validFromEpochMs) +
                    tr(" 至 ", " to ") + formatDateUtc(subscription.validUntilEpochMs),
                style = FlinkType.Small, color = FlinkColors.Secondary,
                modifier = Modifier.padding(top = 6.dp),
            )
            subscription.maxDevices?.let {
                Text(
                    tr("最多设备：", "Max devices: ") + it + tr(" 台", ""),
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            subscription.usageUpdatedAtEpochMs?.let {
                Text(
                    tr("用量更新：", "Usage updated: ") + formatDateUtc(it),
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (used == null && !subscription.unlimited) {
                Text(
                    tr(
                        "用量暂无数据（服务器尚未统计），不代表已用 0。",
                        "No usage data yet (server has not measured); not zero usage.",
                    ),
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        if (subscription.unlimited) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    tr("不限量", "Unlimited"),
                    style = FlinkType.Section.copy(fontSize = 21.sp),
                    color = FlinkColors.Brand,
                )
                Text(
                    tr("已用 ", "Used ") + formatBytes(used),
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        } else if (remaining != null && total != null && total > 0) {
            val fraction = (remaining.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            Box(Modifier.size(105.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(105.dp)) {
                    val strokeWidth = 11.dp.toPx()
                    val inset = strokeWidth / 2
                    val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                    drawArc(
                        FlinkColors.RowDivider, -90f, 360f, false,
                        topLeft = Offset(inset, inset), size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                    )
                    drawArc(
                        FlinkColors.Brand, -90f, 360f * fraction, false,
                        topLeft = Offset(inset, inset), size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                    )
                }
                Text(
                    (kotlin.math.round(fraction * 1000) / 10).toString() + "%",
                    style = FlinkType.Section.copy(fontSize = 20.sp),
                )
            }
            Spacer(Modifier.width(36.dp))
            Column(Modifier.width(190.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                LegendRow(FlinkColors.Brand, tr("剩余", "Remaining"), formatBytes(remaining), true)
                LegendRow(FlinkColors.Placeholder, tr("已用", "Used"), formatBytes(used), false)
                LegendRow(FlinkColors.RowDivider, tr("总量", "Total"), formatBytes(total), false)
            }
        } else {
            Text(
                tr("总流量 ", "Total ") + formatBytes(total) +
                    tr(" · 已用 ", " · Used ") + formatBytes(used) +
                    tr(" · 剩余 ", " · Remaining ") + formatBytes(remaining),
                style = FlinkType.Body, color = FlinkColors.BodyDark,
            )
        }
    }
}

@Composable
private fun LegendRow(dot: Color, label: String, value: String, emphasize: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(10.dp))
        Text(label, style = FlinkType.Footer, color = FlinkColors.Secondary)
        Spacer(Modifier.weight(1f))
        Text(
            value,
            style = FlinkType.SectionSmall.copy(fontSize = 17.sp),
            color = if (emphasize) FlinkColors.Brand else FlinkColors.Ink,
        )
    }
}

@Composable
internal fun PortalSection(onOpenPortal: (PortalDestination) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("用户中心服务", "User center services"), style = FlinkType.Section)
        Text(
            tr(
                "购买、续费、充值、订单、礼品卡和邀请在用户中心完成，点下方在浏览器打开。",
                "Buy, renew, top up, orders, gift cards and invites are in the user center. Open below in your browser.",
            ),
            style = FlinkType.Small, color = FlinkColors.Secondary,
        )
        Spacer(Modifier.height(8.dp))
        val destinations = listOf(
            PortalDestination.PURCHASE_OR_RENEW,
            PortalDestination.RECHARGE,
            PortalDestination.ORDERS,
            PortalDestination.GIFT_CARD,
            PortalDestination.REFERRAL,
        )
        destinations.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { destination ->
                    OutlinedButton(
                        onClick = { onOpenPortal(destination) },
                        modifier = Modifier.height(43.dp),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = FlinkColors.Ink,
                        ),
                    ) {
                        Text(destination.localizedLabel(), style = FlinkType.SmallButton)
                    }
                }
            }
        }
    }
}

/** User-center entry labels in the UI language (the shared-core
 * label stays Chinese-only for other surfaces). */
private fun PortalDestination.localizedLabel(): String = when (this) {
    PortalDestination.PURCHASE_OR_RENEW -> tr("购买 / 续费", "Buy / Renew")
    PortalDestination.RECHARGE -> tr("充值", "Top up")
    PortalDestination.ORDERS -> tr("订单", "Orders")
    PortalDestination.GIFT_CARD -> tr("礼品卡", "Gift cards")
    PortalDestination.REFERRAL -> tr("邀请好友", "Invite friends")
    PortalDestination.REGISTER -> tr("注册账号", "Register")
    PortalDestination.LOGIN_HELP -> tr("登录 / 忘记密码", "Sign in / Forgot password")
}

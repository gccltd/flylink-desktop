package com.flylink.desktop

// Subscription/Portal sections reused inside the concept-V1.0
// account screen (App.kt). The Phase 6 plain AccountSection /
// NodeSection were replaced during the #6+#7 integration by
// concept-styled equivalents (LoginForm / AccountScreen /
// NodesScreen in App.kt) with the same callbacks and honest
// empty states; no account behaviour was dropped.

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc

@Composable
internal fun SubscriptionSection(subscription: SubscriptionSnapshot?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("我的订阅", style = MaterialTheme.typography.titleMedium)
        if (subscription == null) {
            Text("正在同步订阅信息…")
            return@Column
        }
        when (subscription.state) {
            PlanState.NONE ->
                Text("暂无套餐。购买后点“手动同步”即可看到订阅和节点。")
            PlanState.UNKNOWN ->
                Text("套餐状态暂时无法确认，请稍后手动同步；确认前请勿重复购买。")
            else -> {
                Text(
                    "${subscription.planLabel ?: "套餐"} · " +
                        subscription.stateLabel(),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (subscription.unlimited) {
                    Text("流量：不限量，已用 ${formatBytes(subscription.usedBytes)}")
                } else {
                    Text(
                        "总流量 ${formatBytes(subscription.totalBytes)} · " +
                            "已用 ${formatBytes(subscription.usedBytes)} · " +
                            "剩余 ${formatBytes(subscription.remainingBytes)}",
                    )
                }
                if (subscription.usedBytes == null) {
                    Text(
                        "用量暂无数据（服务器尚未统计），不代表已用 0。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    "有效期：${formatDateUtc(subscription.validFromEpochMs)}" +
                        " 至 ${formatDateUtc(subscription.validUntilEpochMs)}",
                )
                subscription.usageUpdatedAtEpochMs?.let {
                    Text(
                        "用量更新：${formatDateUtc(it)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                subscription.maxDevices?.let {
                    Text(
                        "最多设备：$it 台",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PortalSection(onOpenPortal: (PortalDestination) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Portal 服务", style = MaterialTheme.typography.titleMedium)
        Text(
            "购买、续费、充值、订单、礼品卡和邀请在 Portal 完成，" +
                "点下方在浏览器打开。",
            style = MaterialTheme.typography.bodySmall,
        )
        val destinations = listOf(
            PortalDestination.PURCHASE_OR_RENEW,
            PortalDestination.RECHARGE,
            PortalDestination.ORDERS,
            PortalDestination.GIFT_CARD,
            PortalDestination.REFERRAL,
        )
        destinations.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { destination ->
                    OutlinedButton(onClick = { onOpenPortal(destination) }) {
                        Text(destination.label)
                    }
                }
            }
        }
    }
}

package com.flylink.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.filterNodes
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc

@Composable
internal fun AccountSection(
    account: AccountUiState,
    onLogin: (String, String, Boolean) -> Unit,
    onSubmitTotp: (String) -> Unit,
    onCancelTotp: () -> Unit,
    onLogout: () -> Unit,
    onRestore: () -> Unit,
    onSync: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        account.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        account.notice?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium)
        }
        when (account.phase) {
            AccountPhase.RESTORING -> Text("正在恢复登录状态…")
            AccountPhase.SIGNED_OUT, AccountPhase.SIGNING_IN -> {
                var email by remember(account.rememberedEmail) {
                    mutableStateOf(account.rememberedEmail ?: "")
                }
                var password by remember { mutableStateOf("") }
                var rememberMe by remember { mutableStateOf(true) }
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("邮箱") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = rememberMe,
                        onCheckedChange = { rememberMe = it },
                    )
                    Text("记住登录")
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (account.persistentSessionAvailable) {
                            "登录状态由${account.secureStoreLabel}保护，不保存密码。"
                        } else {
                            "当前系统安全存储接入中，重启后需重新登录；不保存密码。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Button(
                    onClick = {
                        val submitted = password
                        password = ""
                        onLogin(email, submitted, rememberMe)
                    },
                    enabled = account.phase != AccountPhase.SIGNING_IN,
                ) {
                    Text(
                        if (account.phase == AccountPhase.SIGNING_IN) {
                            "登录中…"
                        } else {
                            "登录"
                        },
                    )
                }
                Row {
                    if (account.rememberedEmail != null) {
                        TextButton(onClick = onRestore) { Text("恢复登录") }
                    }
                    TextButton(
                        onClick = { onOpenPortal(PortalDestination.REGISTER) },
                    ) { Text("注册账号") }
                    TextButton(
                        onClick = { onOpenPortal(PortalDestination.LOGIN_HELP) },
                    ) { Text("忘记密码") }
                }
            }
            AccountPhase.TOTP_REQUIRED -> {
                var code by remember { mutableStateOf("") }
                Text("该账号已开启动态验证码，请输入验证器中的 6 位验证码。")
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text("动态验证码") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    Button(onClick = {
                        val submitted = code
                        code = ""
                        onSubmitTotp(submitted)
                    }) { Text("验证并登录") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onCancelTotp) { Text("取消") }
                }
            }
            AccountPhase.SIGNED_IN -> {
                Text(
                    account.email ?: "",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    if (account.persistentSessionAvailable) {
                        "登录状态由${account.secureStoreLabel}保护。"
                    } else {
                        "当前为仅本次运行登录，重启后需重新登录。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Row {
                    OutlinedButton(
                        onClick = onSync,
                        enabled = !account.syncing,
                    ) {
                        Text(if (account.syncing) "同步中…" else "手动同步")
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onLogout) { Text("退出登录") }
                }
                account.lastSyncEpochMs?.let {
                    Text(
                        "上次同步：${formatDateUtc(it)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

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
internal fun NodeSection(
    account: AccountUiState,
    onSelectNode: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onSync: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val prefs = account.nodePrefs
    val visible = filterNodes(account.nodes, query)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("节点", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(8.dp))
            Text(
                "共 ${account.nodes.size} 个",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onSync, enabled = !account.syncing) {
                Text("同步节点")
            }
        }
        if (account.nodes.isEmpty()) {
            Text(
                if (account.syncing) {
                    "正在同步节点…"
                } else {
                    "暂无节点。确认已有生效套餐后点“同步节点”；" +
                        "仍为空请到 Portal 查看订阅状态。"
                },
            )
            return@Column
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索节点（名称或协议）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val favorites = account.nodes.filter {
            prefs != null && it.id in prefs.favoriteIds
        }
        if (favorites.isNotEmpty() && query.isBlank()) {
            Text("收藏", style = MaterialTheme.typography.titleSmall)
            favorites.forEach { node ->
                NodeRow(node.id, account, onSelectNode, onToggleFavorite)
            }
        }
        val recents = prefs?.recentIds
            ?.mapNotNull { id -> account.nodes.firstOrNull { it.id == id } }
            ?: emptyList()
        if (recents.isNotEmpty() && query.isBlank()) {
            Text("最近使用", style = MaterialTheme.typography.titleSmall)
            recents.forEach { node ->
                NodeRow(node.id, account, onSelectNode, onToggleFavorite)
            }
        }
        Text("全部节点", style = MaterialTheme.typography.titleSmall)
        if (visible.isEmpty()) {
            Text("没有匹配「$query」的节点。")
        }
        visible.forEach { node ->
            NodeRow(node.id, account, onSelectNode, onToggleFavorite)
        }
    }
}

@Composable
private fun NodeRow(
    nodeId: String,
    account: AccountUiState,
    onSelectNode: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
) {
    val node = account.nodes.firstOrNull { it.id == nodeId } ?: return
    val prefs = account.nodePrefs
    val selected = prefs?.selectedNodeId == node.id
    val favorite = prefs != null && node.id in prefs.favoriteIds
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                (if (selected) "● " else "") + node.name,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                when {
                    node.info -> "服务通知，不可选择"
                    !node.supported -> "${node.protocol} · 当前版本不支持"
                    selected -> "${node.protocol} · 已选择"
                    else -> node.protocol
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        TextButton(
            onClick = { onToggleFavorite(node.id) },
            enabled = node.selectable,
        ) {
            Text(if (favorite) "★" else "☆")
        }
        OutlinedButton(
            onClick = { onSelectNode(node.id) },
            enabled = node.selectable && !selected,
        ) {
            Text(if (selected) "已选择" else "选择")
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

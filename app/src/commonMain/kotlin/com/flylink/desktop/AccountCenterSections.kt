package com.flylink.desktop

// Account-center integrated single page (Yi 2026-12-21 concept,
// implemented 2026-12-22): one vertical page, left label column,
// sections separated by light dividers — not a stack of cards.
// Order: 账户 → 套餐/流量 → 购买/续费 → 充值 → 订单 → 礼品卡 →
// 邀请 → 钱包 → 安全 → Telegram/官网/GitHub capsules.
// Every number is server data or an honest empty/error state with
// retry; the concept image's example figures never appear here.

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc

@Composable
internal fun AccountCenterIntegrated(
    account: AccountUiState,
    actions: AccountCenterActions,
    onSync: () -> Unit,
    onOpenExternal: (String) -> Unit,
) {
    val center = account.center
    LaunchedEffect(account.signedIn) {
        if (account.signedIn && !account.subLinkMode) actions.load(false)
    }
    Column {
        AccountHeaderRow(account, onSync, actions)
        center.actionMessage?.let { message ->
            Spacer(Modifier.height(12.dp))
            NoticeBar(message, error = false)
        }
        center.actionError?.let { message ->
            Spacer(Modifier.height(12.dp))
            NoticeBar(message, error = true)
        }
        SectionDivider()
        PlanSection(account.subscription, account.syncing, onSync)
        SectionDivider()
        PurchaseSection(center, actions)
        SectionDivider()
        RechargeSection(center, actions)
        SectionDivider()
        OrdersSection(center, actions)
        SectionDivider()
        GiftSection(center, actions)
        SectionDivider()
        ReferralSection(center, actions)
        SectionDivider()
        WalletSection(center, actions)
        SectionDivider()
        SecuritySection(account, center, actions)
        Spacer(Modifier.height(8.dp))
        OfficialCapsules(onOpenExternal)
    }
}

@Composable
private fun NoticeBar(text: String, error: Boolean) {
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (error) FlinkColors.DangerBg else FlinkColors.ConnectedBadgeBg)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text,
            style = FlinkType.Small,
            color = if (error) FlinkColors.DangerText else FlinkColors.ConnectedText,
        )
    }
}

@Composable
private fun SectionDivider() {
    Spacer(Modifier.height(20.dp))
    Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.RowDivider))
    Spacer(Modifier.height(20.dp))
}

/** Left label column + content, the concept's section rhythm. */
@Composable
private fun SectionRow(
    label: String,
    sublabel: String,
    content: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxWidth()) {
        Column(Modifier.width(132.dp).padding(end = 16.dp)) {
            Text(label, style = FlinkType.SectionSmall)
            if (sublabel.isNotEmpty()) {
                Text(
                    sublabel,
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        Column(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun SectionError(
    center: AccountCenterState,
    section: CenterSection,
    actions: AccountCenterActions,
) {
    val error = center.errors[section] ?: return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            error,
            style = FlinkType.Small,
            color = FlinkColors.DangerText,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(10.dp))
        GhostButton(tr("重试", "Retry")) { actions.load(true) }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun LoadingText() {
    Text(
        tr("正在加载…", "Loading…"),
        style = FlinkType.Small,
        color = FlinkColors.Secondary,
    )
}

@Composable
private fun EmptyText(text: String) {
    Text(text, style = FlinkType.Body, color = FlinkColors.Secondary)
}

@Composable
private fun PrimarySmallButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.height(42.dp),
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = FlinkColors.Brand,
            contentColor = Color.White,
        ),
    ) {
        Text(text, style = FlinkType.SmallButton, color = Color.White)
    }
}

@Composable
private fun GhostButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.height(42.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.White,
            contentColor = FlinkColors.Brand,
        ),
    ) {
        Text(text, style = FlinkType.SmallButton, color = FlinkColors.Brand)
    }
}

/** Selectable pill (offer / amount / method / theme). */
@Composable
private fun SelectPill(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) Color.White else FlinkColors.SelectedBg,
            )
            .border(
                1.dp,
                if (selected) FlinkColors.Brand else FlinkColors.LineWrap,
                RoundedCornerShape(10.dp),
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text,
            style = if (selected) FlinkType.SmallStrong else FlinkType.Small,
            color = if (selected) FlinkColors.Brand else FlinkColors.BodyDark,
            maxLines = 1,
        )
    }
}

@Composable
private fun CenterField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = {
            Text(placeholder, style = FlinkType.Small, color = FlinkColors.Placeholder)
        },
        singleLine = true,
        textStyle = FlinkType.Body,
        visualTransformation = if (password) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        shape = RoundedCornerShape(10.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = FlinkColors.Brand,
            unfocusedBorderColor = FlinkColors.ControlBorder,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
        ),
        modifier = modifier.height(48.dp),
    )
}

@Composable
private fun CopyButton(text: String, label: String = tr("复制", "Copy")) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    GhostButton(if (copied) tr("已复制", "Copied") else label) {
        clipboard.setText(AnnotatedString(text))
        copied = true
    }
}

/** QR modules with quiet zone, drawn from encoded rows. */
@Composable
private fun QrCanvas(rows: List<String>, sizeDp: Int = 176) {
    if (rows.isEmpty()) return
    Box(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
            .padding(12.dp),
    ) {
        Canvas(Modifier.size(sizeDp.dp)) {
            val modules = rows.size
            val cell = size.width / modules
            for (y in rows.indices) {
                val row = rows[y]
                for (x in row.indices) {
                    if (row[x] == '1') {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(x * cell, y * cell),
                            size = Size(cell + 0.5f, cell + 0.5f),
                        )
                    }
                }
            }
        }
    }
}

// --- 账户 -------------------------------------------------------------

@Composable
private fun AccountHeaderRow(
    account: AccountUiState,
    onSync: () -> Unit,
    actions: AccountCenterActions,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(56.dp).clip(CircleShape).background(FlinkColors.Brand),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                account.email?.firstOrNull()?.uppercase() ?: "F",
                color = Color.White,
                style = FlinkType.AvatarInitial,
            )
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    account.email ?: tr("已登录", "Signed in"),
                    style = FlinkType.Section,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (account.subscription?.state == PlanState.ACTIVE) {
                    Spacer(Modifier.width(10.dp))
                    Box(
                        Modifier.clip(RoundedCornerShape(10.dp))
                            .background(FlinkColors.ConnectedBadgeBg)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            tr("会员有效", "Active member"),
                            style = FlinkType.CaptionStrong,
                            color = FlinkColors.ConnectedText,
                        )
                    }
                }
            }
            Text(
                buildString {
                    append(tr("FlinkVPN 个人账户", "FlinkVPN personal account"))
                    account.lastSyncEpochMs?.let {
                        append(tr(" · 上次同步 ", " · Last sync "))
                        append(formatDateUtc(it))
                    }
                    if (!account.persistentSessionAvailable) {
                        append(
                            tr(
                                " · 仅本次运行登录",
                                " · This run only",
                            ),
                        )
                    }
                },
                style = FlinkType.Small,
                color = FlinkColors.Secondary,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        GhostButton(
            if (account.syncing) tr("同步中…", "Syncing…")
            else tr("刷新", "Refresh"),
            enabled = !account.syncing,
        ) {
            onSync()
            actions.load(true)
        }
    }
}

// --- 套餐 / 流量 ---------------------------------------------------------

@Composable
private fun PlanSection(
    subscription: SubscriptionSnapshot?,
    syncing: Boolean,
    onSync: () -> Unit,
) {
    SectionRow(tr("套餐流量", "Plan & data"), tr("当前订阅", "Current plan")) {
        if (subscription == null) {
            LoadingText()
            return@SectionRow
        }
        when (subscription.state) {
            PlanState.NONE -> EmptyText(
                tr(
                    "暂无套餐，可在下方购买，购买后自动同步节点。",
                    "No plan yet. Buy below; nodes sync automatically after purchase.",
                ),
            )
            PlanState.UNKNOWN -> EmptyText(
                tr(
                    "套餐状态暂时无法确认，请稍后刷新；确认前请勿重复购买。",
                    "Plan status cannot be confirmed yet. Refresh later; do not buy again before confirming.",
                ),
            )
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        subscription.planLabel ?: tr("套餐", "Plan"),
                        style = FlinkType.CardTitle,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        subscription.state.localizedLabel(),
                        style = FlinkType.SmallStrong,
                        color = if (subscription.state == PlanState.ACTIVE) {
                            FlinkColors.ConnectedText
                        } else {
                            FlinkColors.Secondary
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        tr("到期 ", "Expires ") +
                            formatDateUtc(subscription.validUntilEpochMs),
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                    )
                }
                Spacer(Modifier.height(10.dp))
                if (subscription.unlimited) {
                    Text(
                        tr("不限量 · 已用 ", "Unlimited · Used ") +
                            formatBytes(subscription.usedBytes),
                        style = FlinkType.Body,
                        color = FlinkColors.BodyDark,
                    )
                } else {
                    val total = subscription.totalBytes
                    val used = subscription.usedBytes
                    val remaining = subscription.remainingBytes
                    Text(
                        tr("已用 ", "Used ") + formatBytes(used) +
                            tr(" · 剩余 ", " · Remaining ") +
                            formatBytes(remaining) +
                            tr(" · 总量 ", " · Total ") + formatBytes(total),
                        style = FlinkType.Body,
                        color = FlinkColors.BodyDark,
                    )
                    if (total != null && total > 0 && used != null) {
                        Spacer(Modifier.height(8.dp))
                        val fraction = (used.toFloat() / total.toFloat())
                            .coerceIn(0f, 1f)
                        Box(
                            Modifier.fillMaxWidth().height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(FlinkColors.RowDivider),
                        ) {
                            Box(
                                Modifier.fillMaxWidth(fraction).height(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(FlinkColors.Brand),
                            )
                        }
                    } else if (used == null) {
                        Text(
                            tr(
                                "用量暂无数据（服务器尚未统计），不代表已用 0。",
                                "No usage data yet (server has not measured); not zero usage.",
                            ),
                            style = FlinkType.Small,
                            color = FlinkColors.Secondary,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                subscription.maxDevices?.let {
                    Text(
                        tr("最多设备：", "Max devices: ") + it + tr(" 台", ""),
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }
}

// --- 购买 / 续费 ---------------------------------------------------------

@Composable
private fun PurchaseSection(
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(
        tr("购买续费", "Buy / Renew"),
        tr("选套餐后先报价再确认", "Quote first, then confirm"),
    ) {
        SectionError(center, CenterSection.OFFERS, actions)
        val busy = center.busyAction != null
        // Buy/renew sells plans and data packs; gift-card offers
        // belong to the gift section below.
        val buyOffers = center.offers.filter { it.category != "giftcard" }
        if (buyOffers.isEmpty()) {
            if (CenterSection.OFFERS in center.loading) {
                LoadingText()
            } else if (center.errors[CenterSection.OFFERS] == null) {
                EmptyText(tr("暂无可购买套餐。", "No plans available right now."))
            }
            return@SectionRow
        }
        var selectedRef by remember(buyOffers) {
            mutableStateOf(
                buyOffers.firstOrNull { it.category == "plan" }?.offerRef
                    ?: buyOffers.first().offerRef,
            )
        }
        val selected = buyOffers.firstOrNull { it.offerRef == selectedRef }
            ?: buyOffers.first()
        // Offer pills wrap in rows of two so titles stay readable.
        buyOffers.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { offer ->
                    SelectPill(
                        text = offerPillLabel(offer),
                        selected = offer.offerRef == selected.offerRef,
                        enabled = !busy,
                    ) {
                        selectedRef = offer.offerRef
                        actions.dismissQuote()
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (selected.summary().isNotBlank()) {
            Text(
                selected.summary(),
                style = FlinkType.Small,
                color = FlinkColors.Secondary,
            )
            Spacer(Modifier.height(10.dp))
        }
        val quote = center.quote
        if (quote == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("价格 ", "Price ") +
                        formatCoins(selected.baseCoinUnits) + " Coins",
                    style = FlinkType.BodyStrong,
                )
                Spacer(Modifier.weight(1f))
                PrimarySmallButton(
                    if (center.busyAction == "quote") {
                        tr("报价中…", "Quoting…")
                    } else {
                        tr("获取报价", "Get quote")
                    },
                    enabled = !busy,
                ) { actions.quote(selected.offerRef) }
            }
        } else {
            QuotePanel(center, quote, actions)
        }
    }
}

private fun offerPillLabel(offer: CatalogOffer): String {
    val traffic = when {
        offer.monthlyTrafficGb != null -> "${offer.monthlyTrafficGb} GB"
        offer.trafficGb != null -> "${offer.trafficGb} GB"
        else -> offer.title()
    }
    val days = offer.durationDays?.let {
        tr(" / $it 天", " / $it days")
    } ?: tr(" · 不过期", " · No expiry")
    return "$traffic · ${formatCoins(offer.baseCoinUnits)} Coins$days"
}

@Composable
private fun QuotePanel(
    center: AccountCenterState,
    quote: CheckoutQuote,
    actions: AccountCenterActions,
) {
    val busy = center.busyAction != null
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(FlinkColors.SelectedBg)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
            .padding(16.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(quote.offer.title(), style = FlinkType.CardTitle)
                    Text(
                        buildString {
                            append(tr("应付 ", "Pay "))
                            append(formatCoins(quote.amountUnits))
                            append(" Coins")
                            quote.planSwitchKind?.let { kind ->
                                append(" · ")
                                append(planSwitchLabel(kind))
                            }
                            quote.expiresAtEpochMs?.let {
                                append(tr(" · 报价有效至 ", " · Quote until "))
                                append(formatDateUtc(it))
                            }
                        },
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    if (!quote.available) {
                        Text(
                            tr("余额不足，还差 ", "Insufficient balance, short ") +
                                formatCoins(quote.shortfallUnits) +
                                tr(" Coins，请先在下方充值。", " Coins. Top up below first."),
                            style = FlinkType.SmallStrong,
                            color = FlinkColors.DangerText,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                GhostButton(tr("取消", "Cancel"), enabled = !busy) {
                    actions.dismissQuote()
                }
                Spacer(Modifier.width(10.dp))
                PrimarySmallButton(
                    if (center.busyAction == "confirm") {
                        tr("确认中…", "Confirming…")
                    } else {
                        tr("确认购买", "Confirm purchase")
                    },
                    enabled = !busy && quote.available,
                ) { actions.confirmQuote() }
            }
        }
    }
}

private fun planSwitchLabel(kind: String): String = when (kind) {
    "renewal" -> tr("续费", "Renewal")
    "upgrade_inplace" -> tr("升级（立即生效）", "Upgrade (immediate)")
    "upgrade_restart" -> tr("升级（重新计期）", "Upgrade (restart)")
    "downgrade_scheduled" -> tr("降级（下周期生效）", "Downgrade (next cycle)")
    else -> kind
}

// --- 充值 -------------------------------------------------------------

@Composable
private fun RechargeSection(
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(
        tr("充值", "Top up"),
        tr("扫码支付，自动到账", "Scan to pay, auto-credited"),
    ) {
        SectionError(center, CenterSection.RECHARGE_OFFERS, actions)
        val busy = center.busyAction != null
        val active = center.activeRecharge
        if (active != null && !active.terminal) {
            ActiveRechargePanel(center, active, actions)
            Spacer(Modifier.height(14.dp))
        }
        if (center.rechargeOffers.isEmpty()) {
            if (CenterSection.RECHARGE_OFFERS in center.loading) {
                LoadingText()
            } else if (center.errors[CenterSection.RECHARGE_OFFERS] == null) {
                EmptyText(tr("暂无充值档位。", "No top-up options right now."))
            }
            return@SectionRow
        }
        var selectedRef by remember(center.rechargeOffers) {
            mutableStateOf(center.rechargeOffers.first().offerRef)
        }
        var method by remember { mutableStateOf("alipay") }
        val selected = center.rechargeOffers
            .firstOrNull { it.offerRef == selectedRef }
            ?: center.rechargeOffers.first()
        // Only methods the server projects AND desktop supports.
        val methods = listOf("alipay", "wechat_pay").filter {
            selected.paymentMethods.isEmpty() || it in selected.paymentMethods
        }
        if (method !in methods && methods.isNotEmpty()) method = methods.first()
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            center.rechargeOffers.forEach { offer ->
                SelectPill(
                    text = offer.priceLabel(),
                    selected = offer.offerRef == selected.offerRef,
                    enabled = !busy,
                ) { selectedRef = offer.offerRef }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            methods.forEach { m ->
                SelectPill(
                    text = if (m == "alipay") tr("支付宝", "Alipay")
                    else tr("微信支付", "WeChat Pay"),
                    selected = method == m,
                    enabled = !busy,
                ) { method = m }
            }
            Spacer(Modifier.weight(1f))
            Text(
                tr("到账 ", "Get ") +
                    formatCoins(selected.paidCoinUnits) + " Coins",
                style = FlinkType.BodyStrong,
            )
            Spacer(Modifier.width(12.dp))
            PrimarySmallButton(
                if (center.busyAction == "recharge") {
                    tr("创建中…", "Creating…")
                } else {
                    tr("充值", "Top up")
                },
                enabled = !busy && methods.isNotEmpty(),
            ) { actions.createRecharge(selected.offerRef, method) }
        }
        if (methods.isEmpty()) {
            Text(
                tr(
                    "该档位暂不支持支付宝/微信支付。",
                    "This option does not support Alipay/WeChat Pay.",
                ),
                style = FlinkType.Small,
                color = FlinkColors.Secondary,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun ActiveRechargePanel(
    center: AccountCenterState,
    order: RechargeOrder,
    actions: AccountCenterActions,
) {
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(FlinkColors.SelectedBg)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
            .padding(16.dp),
    ) {
        Row {
            if (center.rechargeQrRows.isNotEmpty()) {
                QrCanvas(center.rechargeQrRows)
                Spacer(Modifier.width(18.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    tr("请扫码支付", "Scan to pay"),
                    style = FlinkType.CardTitle,
                )
                Text(
                    buildString {
                        append(
                            if (order.paymentMethod == "wechat_pay") {
                                tr("微信支付", "WeChat Pay")
                            } else {
                                tr("支付宝", "Alipay")
                            },
                        )
                        append(tr(" · 到账 ", " · Get "))
                        append(formatCoins(order.expectedPaidCoinUnits))
                        append(" Coins")
                    },
                    style = FlinkType.Body,
                    color = FlinkColors.BodyDark,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Text(
                    rechargeStatusLabel(order.status) +
                        tr(
                            "，支付后自动确认到账，请勿重复付款。",
                            ". Crediting is confirmed automatically; do not pay twice.",
                        ),
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
                order.expiresAtEpochMs?.let {
                    Text(
                        tr("订单有效至 ", "Order valid until ") +
                            formatDateUtc(it),
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (center.rechargeQrRows.isEmpty()) {
                    Text(
                        tr(
                            "支付二维码暂不可用，请稍后刷新订单查看状态，不要重复创建订单。",
                            "Payment QR unavailable. Refresh orders later; do not create another order.",
                        ),
                        style = FlinkType.SmallStrong,
                        color = FlinkColors.DangerText,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))
                GhostButton(tr("关闭二维码", "Close QR")) {
                    actions.dismissRecharge()
                }
            }
        }
    }
}

private fun rechargeStatusLabel(status: String): String = when (status) {
    "created", "entry_ready" -> tr("等待支付", "Awaiting payment")
    "pending" -> tr("支付处理中", "Payment processing")
    "payment_verified" -> tr("支付已确认，入账中", "Payment verified, crediting")
    "credited" -> tr("已到账", "Credited")
    "expired" -> tr("已过期", "Expired")
    "failed_no_charge" -> tr("未完成（未扣款）", "Not completed (not charged)")
    "reconciliation_required" -> tr("待人工核对", "Needs manual review")
    else -> status
}

// --- 订单 -------------------------------------------------------------

@Composable
private fun OrdersSection(
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(tr("订单", "Orders"), tr("套餐与充值合并", "Plans + top-ups")) {
        SectionError(center, CenterSection.ORDERS, actions)
        val orders = center.orders
        if (orders.isEmpty()) {
            if (CenterSection.ORDERS in center.loading) {
                LoadingText()
            } else if (center.errors[CenterSection.ORDERS] == null) {
                EmptyText(tr("暂无订单。", "No orders yet."))
            }
            return@SectionRow
        }
        var showAll by remember { mutableStateOf(false) }
        var confirmCancelRef by remember { mutableStateOf<String?>(null) }
        val visible = if (showAll) orders else orders.take(5)
        visible.forEach { order ->
            OrderRow(
                order = order,
                nowMs = center.loadedAtEpochMs ?: 0L,
                busy = center.busyAction != null,
                confirmingCancel = confirmCancelRef == order.orderRef,
                onAskCancel = { confirmCancelRef = order.orderRef },
                onConfirmCancel = {
                    confirmCancelRef = null
                    actions.cancelOrder(order.orderRef)
                },
                onDismissCancel = { confirmCancelRef = null },
            )
        }
        Row(
            Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (orders.size > 5) {
                GhostButton(
                    if (showAll) tr("收起", "Show less")
                    else tr("全部订单", "All orders"),
                ) { showAll = !showAll }
            }
            if (center.ordersHasMore) {
                GhostButton(
                    tr("加载更多", "Load more"),
                    enabled = CenterSection.ORDERS !in center.loading,
                ) { actions.loadMoreOrders() }
            }
        }
    }
}

@Composable
private fun OrderRow(
    order: CenterOrder,
    nowMs: Long,
    busy: Boolean,
    confirmingCancel: Boolean,
    onAskCancel: () -> Unit,
    onConfirmCancel: () -> Unit,
    onDismissCancel: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                when (order) {
                    is CenterOrder.Commerce -> order.order.title()
                    is CenterOrder.Recharge -> tr("充值 ", "Top up ") +
                        formatCoins(order.order.expectedPaidCoinUnits) +
                        " Coins"
                },
                style = FlinkType.BodyStrong,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    append(formatDateUtc(order.createdAtEpochMs))
                    append(" · ")
                    when (order) {
                        is CenterOrder.Commerce -> {
                            append(formatCoins(order.order.amountUnits))
                            append(" Coins")
                        }
                        is CenterOrder.Recharge -> append(
                            RechargeOffer(
                                offerRef = order.order.offerRef,
                                paidCoinUnits = order.order.expectedPaidCoinUnits,
                                amountMinor = order.order.amountMinor,
                                currency = order.order.currency,
                                currencyExponent = order.order.currencyExponent,
                                paymentMethods = emptyList(),
                            ).priceLabel(),
                        )
                    }
                    append(tr(" · 订单号 ", " · Order "))
                    append(order.orderRef)
                },
                style = FlinkType.Small,
                color = FlinkColors.Secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        val (statusText, statusColor) = when (order) {
            is CenterOrder.Commerce -> commerceStatusLabel(order.order)
            is CenterOrder.Recharge ->
                rechargeStatusLabel(order.order.status) to
                    if (order.order.credited) {
                        FlinkColors.ConnectedText
                    } else {
                        FlinkColors.Secondary
                    }
        }
        Text(statusText, style = FlinkType.SmallStrong, color = statusColor)
        if (order is CenterOrder.Commerce &&
            order.order.cancellable(nowMs)
        ) {
            Spacer(Modifier.width(10.dp))
            if (confirmingCancel) {
                GhostButton(tr("确定取消", "Confirm cancel"), enabled = !busy) {
                    onConfirmCancel()
                }
                Spacer(Modifier.width(6.dp))
                GhostButton(tr("不取消", "Keep"), enabled = !busy) {
                    onDismissCancel()
                }
            } else {
                GhostButton(tr("取消订单", "Cancel"), enabled = !busy) {
                    onAskCancel()
                }
            }
        }
    }
}

private fun commerceStatusLabel(
    order: CommerceOrder,
): Pair<String, Color> = when {
    order.fulfillmentStatus == "delivered" ->
        tr("已完成", "Completed") to FlinkColors.ConnectedText
    order.fulfillmentStatus == "failed" ->
        tr("交付失败", "Delivery failed") to FlinkColors.DangerText
    order.paymentStatus == "captured" ->
        tr("已支付，交付中", "Paid, delivering") to FlinkColors.Brand
    order.paymentStatus == "held" || order.paymentStatus == "capture_pending" ->
        tr("处理中", "Processing") to FlinkColors.Secondary
    order.paymentStatus == "cancelled" ->
        tr("已取消", "Cancelled") to FlinkColors.Secondary
    order.paymentStatus == "capture_failed" ->
        tr("支付失败", "Payment failed") to FlinkColors.DangerText
    order.paymentStatus == "reconciliation_required" ->
        tr("待人工核对", "Needs manual review") to FlinkColors.DangerText
    else -> order.paymentStatus to FlinkColors.Secondary
}

// --- 礼品卡 -------------------------------------------------------------

private val GIFT_THEMES = listOf(
    "tech-future" to ("科技未来" to "Tech Future"),
    "cute-flink" to ("可爱飞连" to "Cute Flink"),
    "black-gold" to ("黑金" to "Black Gold"),
)

@Composable
private fun GiftSection(
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(
        tr("礼品卡", "Gift cards"),
        tr("兑换 / 购买 / 赠送", "Redeem / buy / gift"),
    ) {
        SectionError(center, CenterSection.GIFTS, actions)
        val busy = center.busyAction != null
        var code by remember { mutableStateOf("") }
        // Redeem: preview face value first, then explicit redeem.
        Row(verticalAlignment = Alignment.CenterVertically) {
            CenterField(
                value = code,
                onValueChange = { code = it.trim() },
                placeholder = tr("输入礼品卡卡密", "Enter gift card code"),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            GhostButton(
                tr("查看面值", "Preview"),
                enabled = !busy && code.isNotEmpty(),
            ) { actions.previewGift(code) }
            Spacer(Modifier.width(10.dp))
            PrimarySmallButton(
                if (center.busyAction == "gift-redeem") {
                    tr("兑换中…", "Redeeming…")
                } else {
                    tr("兑换", "Redeem")
                },
                enabled = !busy && code.isNotEmpty(),
            ) { actions.redeemGift(code) }
        }
        center.giftPreview?.let { preview ->
            Spacer(Modifier.height(10.dp))
            Text(
                buildString {
                    append(preview.title)
                    when (preview.kind) {
                        "coins" -> preview.amountUnits?.let {
                            append(" · ")
                            append(formatCoins(it))
                            append(" Coins")
                        }
                        else -> {
                            preview.monthlyTrafficGb?.let {
                                append(" · $it GB")
                                append(tr("/月", "/mo"))
                            }
                            preview.durationDays?.let {
                                append(tr(" · $it 天", " · $it days"))
                            }
                        }
                    }
                    preview.claimEndAtEpochMs?.let {
                        append(tr(" · 领取截止 ", " · Claim by "))
                        append(formatDateUtc(it))
                    }
                },
                style = FlinkType.Body,
                color = FlinkColors.BodyDark,
            )
        }
        center.lastRedemption?.let { redemption ->
            Spacer(Modifier.height(8.dp))
            Text(
                if (redemption.credited) {
                    tr("兑换成功，已到账。", "Redeemed and credited.")
                } else {
                    tr("兑换状态：", "Redemption status: ") + redemption.status
                },
                style = FlinkType.SmallStrong,
                color = FlinkColors.ConnectedText,
            )
        }

        Spacer(Modifier.height(16.dp))
        Text(tr("购买礼品卡", "Buy a gift card"), style = FlinkType.CardTitle)
        Text(
            tr(
                "用已购 Coins 购买，买家本人不能领取；领取链接谁拿到谁可领取，请只发给朋友本人。",
                "Paid with purchased Coins; the buyer cannot claim it. Whoever holds the claim link can claim — send it only to your friend.",
            ),
            style = FlinkType.Small,
            color = FlinkColors.Secondary,
            modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
        )
        if (center.offers.isEmpty()) {
            if (CenterSection.OFFERS in center.loading) {
                LoadingText()
            } else {
                EmptyText(tr("套餐目录暂不可用，无法购买。", "Catalog unavailable."))
            }
        } else {
            var giftOfferRef by remember(center.offers) {
                mutableStateOf(
                    center.offers.firstOrNull { it.category == "plan" }
                        ?.offerRef ?: center.offers.first().offerRef,
                )
            }
            var themeId by remember { mutableStateOf(GIFT_THEMES.first().first) }
            var confirming by remember { mutableStateOf(false) }
            val giftOffer = center.offers
                .firstOrNull { it.offerRef == giftOfferRef }
                ?: center.offers.first()
            center.offers.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { offer ->
                        SelectPill(
                            text = offerPillLabel(offer),
                            selected = offer.offerRef == giftOffer.offerRef,
                            enabled = !busy,
                        ) {
                            giftOfferRef = offer.offerRef
                            confirming = false
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GIFT_THEMES.forEach { (id, names) ->
                    SelectPill(
                        text = tr(names.first, names.second),
                        selected = themeId == id,
                        enabled = !busy,
                    ) { themeId = id }
                }
                Spacer(Modifier.weight(1f))
                if (confirming) {
                    GhostButton(tr("再想想", "Back"), enabled = !busy) {
                        confirming = false
                    }
                    Spacer(Modifier.width(8.dp))
                    PrimarySmallButton(
                        tr("确认支付 ", "Pay ") +
                            formatCoins(giftOffer.baseCoinUnits) + " Coins",
                        enabled = !busy,
                    ) {
                        confirming = false
                        actions.purchaseGift(giftOffer.offerRef, themeId)
                    }
                } else {
                    PrimarySmallButton(
                        if (center.busyAction == "gift-purchase") {
                            tr("购买中…", "Buying…")
                        } else {
                            tr("购买礼品卡", "Buy gift card")
                        },
                        enabled = !busy,
                    ) { confirming = true }
                }
            }
        }

        center.giftClaim?.let { claim ->
            Spacer(Modifier.height(14.dp))
            GiftClaimPanel(claim, center, actions)
        }

        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("我的礼品", "My gifts"), style = FlinkType.CardTitle)
            center.giftStatsSent?.let { sent ->
                Spacer(Modifier.width(10.dp))
                Text(
                    tr("已送出 $sent 张", "$sent sent") +
                        (center.giftStatsPending?.let {
                            tr(" · 待领取 $it 张", " · $it pending")
                        } ?: "") +
                        (center.giftStatsClaimed?.let {
                            tr(" · 已领取 $it 张", " · $it claimed")
                        } ?: ""),
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                )
            }
        }
        if (center.myGifts.isEmpty()) {
            if (CenterSection.GIFTS in center.loading) {
                LoadingText()
            } else if (center.errors[CenterSection.GIFTS] == null) {
                EmptyText(
                    tr(
                        "还没有送出的礼品卡。",
                        "No gift cards sent yet.",
                    ),
                )
            }
        } else {
            center.myGifts.take(5).forEach { gift ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            gift.title,
                            style = FlinkType.BodyStrong,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            formatCoins(gift.priceCoins) + " Coins · " +
                                formatDateUtc(gift.createdAtEpochMs) +
                                (gift.claimEndAtEpochMs?.let {
                                    tr(" · 领取截止 ", " · Claim by ") +
                                        formatDateUtc(it)
                                } ?: ""),
                            style = FlinkType.Small,
                            color = FlinkColors.Secondary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        giftStatusLabel(gift),
                        style = FlinkType.SmallStrong,
                        color = if (gift.claimedAtEpochMs != null) {
                            FlinkColors.ConnectedText
                        } else {
                            FlinkColors.Secondary
                        },
                    )
                    if (gift.claimedAtEpochMs == null &&
                        gift.status in setOf("pending", "unclaimed", "issued")
                    ) {
                        Spacer(Modifier.width(10.dp))
                        GhostButton(
                            tr("补发链接", "Reissue link"),
                            enabled = !busy,
                        ) { actions.reissueGift(gift.purchaseRef) }
                    }
                }
            }
        }
    }
}

private fun giftStatusLabel(gift: MyGift): String = when {
    gift.claimedAtEpochMs != null || gift.status == "claimed" ->
        tr("已领取", "Claimed")
    gift.status == "expired" -> tr("已过期", "Expired")
    gift.status in setOf("pending", "unclaimed", "issued") ->
        tr("待领取", "Pending")
    else -> gift.status
}

@Composable
private fun GiftClaimPanel(
    claim: GiftClaim,
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    val busy = center.busyAction != null
    var email by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(FlinkColors.SelectedBg)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
            .padding(16.dp),
    ) {
        Row {
            if (claim.qrRows.isNotEmpty()) {
                QrCanvas(claim.qrRows, sizeDp = 132)
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    tr("领取链接已生成", "Claim link ready"),
                    style = FlinkType.CardTitle,
                )
                Text(
                    tr(
                        "谁拿到链接谁可领取，请只发给朋友本人，不要发到公开渠道。",
                        "Whoever holds the link can claim. Send it only to your friend.",
                    ),
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
                claim.claimEndAtEpochMs?.let {
                    Text(
                        tr("领取截止 ", "Claim by ") + formatDateUtc(it),
                        style = FlinkType.Small,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (claim.claimLink.isNotBlank()) {
                        CopyButton(
                            claim.claimLink,
                            tr("复制领取链接", "Copy claim link"),
                        )
                    }
                    CopyButton(claim.code, tr("复制卡密", "Copy code"))
                    GhostButton(tr("关闭", "Close")) {
                        actions.clearGiftClaim()
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CenterField(
                        value = email,
                        onValueChange = { email = it.trim() },
                        placeholder = tr("朋友邮箱（邮件赠送）", "Friend's email"),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    GhostButton(
                        if (center.busyAction == "gift-email") {
                            tr("发送中…", "Sending…")
                        } else {
                            tr("邮件赠送", "Email gift")
                        },
                        enabled = !busy && email.isNotEmpty(),
                    ) { actions.giftEmail(claim.code, email, message) }
                }
                Spacer(Modifier.height(8.dp))
                CenterField(
                    value = message,
                    onValueChange = { if (it.length <= 200) message = it },
                    placeholder = tr("留言（可选）", "Message (optional)"),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// --- 邀请 -------------------------------------------------------------

@Composable
private fun ReferralSection(
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(
        tr("邀请", "Invite"),
        tr("好友首充返奖励", "First top-up rewards"),
    ) {
        SectionError(center, CenterSection.REFERRAL, actions)
        val busy = center.busyAction != null
        val profile = center.referralProfile
        if (profile == null) {
            if (CenterSection.REFERRAL in center.loading) {
                LoadingText()
            } else if (center.errors[CenterSection.REFERRAL] == null) {
                EmptyText(tr("邀请信息暂不可用。", "Referral unavailable."))
            }
            return@SectionRow
        }
        if (!profile.eligible) {
            EmptyText(
                tr(
                    "当前账号暂不符合邀请资格。",
                    "This account is not eligible for referrals yet.",
                ),
            )
            return@SectionRow
        }
        val rateText = profile.rateBps?.let { bps ->
            val percent = bps / 100
            val frac = (bps % 100).toString().padStart(2, '0')
                .trimEnd('0')
            if (frac.isEmpty()) "$percent%" else "$percent.$frac%"
        }
        Text(
            buildString {
                if (rateText != null) {
                    append(tr("好友首充返 ", "Earn "))
                    append(rateText)
                    append(tr(" 奖励 Coins", " reward Coins on first top-up"))
                } else {
                    append(
                        tr(
                            "奖励比例以服务端规则为准（暂未下发）。",
                            "Reward rate follows server policy (not projected yet).",
                        ),
                    )
                }
                profile.attributionDays?.let {
                    append(tr(" · 链接有效 $it 天", " · Link valid $it days"))
                }
            },
            style = FlinkType.Small,
            color = FlinkColors.Secondary,
        )
        Spacer(Modifier.height(10.dp))
        if (profile.link != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(FlinkColors.SelectedBg)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        profile.link,
                        style = FlinkType.Body,
                        color = FlinkColors.BodyDark,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                CopyButton(profile.link, tr("复制链接", "Copy link"))
            }
        } else {
            PrimarySmallButton(
                if (center.busyAction == "referral-link") {
                    tr("生成中…", "Creating…")
                } else {
                    tr("生成邀请链接", "Create invite link")
                },
                enabled = !busy,
            ) { actions.createReferralLink() }
        }
        center.referralPerformance?.let { perf ->
            Spacer(Modifier.height(12.dp))
            Text(
                tr("已邀请 ", "Invited ") + perf.registrations +
                    tr(" 人 · 首充 ", " · First top-ups ") +
                    perf.firstRechargeConversions +
                    tr(" 人 · 累计奖励 ", " · Rewards earned ") +
                    formatCoins(perf.availableRewardCoins) + " Coins" +
                    if (perf.pendingRewardCoins > 0) {
                        tr(" · 待确认 ", " · Pending ") +
                            formatCoins(perf.pendingRewardCoins) + " Coins"
                    } else {
                        ""
                    },
                style = FlinkType.Body,
                color = FlinkColors.BodyDark,
            )
            if (perf.reconciliationRequired) {
                Text(
                    tr(
                        "部分奖励正在核对中，到账后会自动更新。",
                        "Some rewards are being reconciled and will update automatically.",
                    ),
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

// --- 钱包 -------------------------------------------------------------

@Composable
private fun WalletSection(
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(tr("钱包", "Wallet"), tr("Coins 余额", "Coins balance")) {
        SectionError(center, CenterSection.WALLET, actions)
        val wallet = center.wallet
        if (wallet == null) {
            if (CenterSection.WALLET in center.loading) {
                LoadingText()
            } else if (center.errors[CenterSection.WALLET] == null) {
                EmptyText(tr("钱包信息暂不可用。", "Wallet unavailable."))
            }
            return@SectionRow
        }
        if (wallet.status == "not_created") {
            EmptyText(
                tr(
                    "尚无 Coins 入账。首次充值到账后，钱包将自动启用。",
                    "No Coins credited yet. The wallet activates after your first top-up.",
                ),
            )
            return@SectionRow
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                formatCoins(wallet.spendableUnits),
                style = FlinkType.Metric,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                tr("Coins 可用", "Coins spendable"),
                style = FlinkType.Body,
                color = FlinkColors.Secondary,
            )
            if (wallet.status != "active") {
                Spacer(Modifier.width(10.dp))
                Text(
                    when (wallet.status) {
                        "frozen" -> tr("已冻结", "Frozen")
                        "closed" -> tr("已关闭", "Closed")
                        else -> wallet.status
                    },
                    style = FlinkType.SmallStrong,
                    color = FlinkColors.DangerText,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            tr("已购 ", "Purchased ") + formatCoins(wallet.paidCoins) +
                tr(" · 赠送 ", " · Bonus ") + formatCoins(wallet.bonusCoins) +
                tr(" · 奖励 ", " · Reward ") + formatCoins(wallet.rewardCoins) +
                tr(" · 订单预留 ", " · Reserved ") +
                formatCoins(wallet.heldUnits) +
                tr(" · 待确认 ", " · Pending ") +
                formatCoins(wallet.pendingUnits),
            style = FlinkType.Small,
            color = FlinkColors.Secondary,
        )
        Spacer(Modifier.height(12.dp))
        var showLedger by remember { mutableStateOf(false) }
        GhostButton(
            if (showLedger) tr("收起收支明细", "Hide ledger")
            else tr("收支明细", "Ledger"),
        ) { showLedger = !showLedger }
        if (showLedger) {
            Spacer(Modifier.height(8.dp))
            if (center.ledger.isEmpty()) {
                EmptyText(tr("暂无收支记录。", "No ledger entries yet."))
            } else {
                center.ledger.forEach { entry ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                ledgerOperationLabel(entry.operation) +
                                    " · " + coinTypeLabel(entry.coinType),
                                style = FlinkType.Body,
                            )
                            Text(
                                formatDateUtc(entry.occurredAtEpochMs) +
                                    (entry.relatedOrderRef?.let {
                                        tr(" · 订单 ", " · Order ") + it
                                    } ?: ""),
                                style = FlinkType.Small,
                                color = FlinkColors.Secondary,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        val delta = entry.totalDeltaUnits
                        Text(
                            when {
                                delta == null -> formatCoins(entry.amountUnits)
                                delta > 0 -> "+" + formatCoins(delta)
                                delta < 0 -> formatCoins(delta)
                                else -> formatCoins(entry.amountUnits)
                            } + " Coins",
                            style = FlinkType.BodyStrong,
                            color = when {
                                delta != null && delta > 0 ->
                                    FlinkColors.ConnectedText
                                delta != null && delta < 0 ->
                                    FlinkColors.DangerText
                                else -> FlinkColors.BodyDark
                            },
                        )
                    }
                }
                if (center.ledgerHasMore) {
                    Spacer(Modifier.height(8.dp))
                    GhostButton(
                        tr("加载更多", "Load more"),
                        enabled = CenterSection.WALLET !in center.loading,
                    ) { actions.loadMoreLedger() }
                }
            }
        }
    }
}

private fun coinTypeLabel(coinType: String): String = when (coinType) {
    "paid_coins" -> tr("已购 Coins", "Purchased Coins")
    "bonus_coins" -> tr("赠送 Coins", "Bonus Coins")
    "reward_coins" -> tr("奖励 Coins", "Reward Coins")
    else -> coinType
}

private fun ledgerOperationLabel(operation: String): String = when (operation) {
    "credit" -> tr("入账", "Credited")
    "giftcard_purchase_debit" -> tr("购买礼品卡", "Gift card purchase")
    "available_to_held" -> tr("订单预留", "Order reserved")
    "held_to_available" -> tr("预留释放", "Reservation released")
    "held_to_consumed" -> tr("订单扣款", "Order charged")
    "held_to_expired" -> tr("预留过期", "Reservation expired")
    "pending_to_available" -> tr("奖励确认", "Reward confirmed")
    "pending_to_reversed" -> tr("待确认撤销", "Pending reversed")
    "available_to_reversed" -> tr("余额撤销", "Balance reversed")
    "available_to_expired" -> tr("余额过期", "Balance expired")
    else -> operation
}

// --- 安全 -------------------------------------------------------------

@Composable
private fun SecuritySection(
    account: AccountUiState,
    center: AccountCenterState,
    actions: AccountCenterActions,
) {
    SectionRow(tr("安全", "Security"), tr("账号保护", "Account protection")) {
        SectionError(center, CenterSection.SECURITY, actions)
        val busy = center.busyAction != null
        val security = center.security
        if (account.isolatedMode) {
            EmptyText(
                tr(
                    "隔离模式下不提供改密码与二次验证设置（隔离账号由隔离后端管理）。",
                    "Password and 2FA settings are unavailable in isolated mode.",
                ),
            )
            return@SectionRow
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("邮箱验证 ", "Email verified "),
                style = FlinkType.Body,
                color = FlinkColors.BodyDark,
            )
            Text(
                when (security.emailVerified) {
                    true -> tr("已验证", "Verified")
                    false -> tr("未验证", "Not verified")
                    null -> tr("未知", "Unknown")
                },
                style = FlinkType.BodyStrong,
                color = if (security.emailVerified == true) {
                    FlinkColors.ConnectedText
                } else {
                    FlinkColors.Secondary
                },
            )
            Spacer(Modifier.width(24.dp))
            Text(
                tr("二次验证 ", "Two-factor "),
                style = FlinkType.Body,
                color = FlinkColors.BodyDark,
            )
            Text(
                when (security.mfaEnabled) {
                    true -> tr("已开启", "On")
                    false -> tr("未开启", "Off")
                    null -> tr("未知", "Unknown")
                },
                style = FlinkType.BodyStrong,
                color = if (security.mfaEnabled == true) {
                    FlinkColors.ConnectedText
                } else {
                    FlinkColors.Secondary
                },
            )
        }
        if (!security.loaded && CenterSection.SECURITY in center.loading) {
            Spacer(Modifier.height(8.dp))
            LoadingText()
        }

        Spacer(Modifier.height(16.dp))
        Text(tr("修改密码", "Change password"), style = FlinkType.CardTitle)
        var currentPw by remember { mutableStateOf("") }
        var newPw by remember { mutableStateOf("") }
        var confirmPw by remember { mutableStateOf("") }
        var pwHint by remember { mutableStateOf("") }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CenterField(
                value = currentPw,
                onValueChange = { currentPw = it },
                placeholder = tr("当前密码", "Current password"),
                modifier = Modifier.weight(1f),
                password = true,
            )
            CenterField(
                value = newPw,
                onValueChange = { newPw = it },
                placeholder = tr("新密码（至少 8 位）", "New password (8+ chars)"),
                modifier = Modifier.weight(1f),
                password = true,
            )
            CenterField(
                value = confirmPw,
                onValueChange = { confirmPw = it },
                placeholder = tr("确认新密码", "Confirm new password"),
                modifier = Modifier.weight(1f),
                password = true,
            )
        }
        if (pwHint.isNotEmpty()) {
            Text(
                pwHint,
                style = FlinkType.Small,
                color = FlinkColors.DangerText,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        PrimarySmallButton(
            if (center.busyAction == "change-password") {
                tr("修改中…", "Changing…")
            } else {
                tr("修改密码", "Change password")
            },
            enabled = !busy,
        ) {
            pwHint = when {
                currentPw.isEmpty() ->
                    tr("请填写当前密码。", "Enter your current password.")
                newPw.length < 8 ->
                    tr("新密码至少 8 位。", "New password needs 8+ characters.")
                newPw != confirmPw ->
                    tr("两次新密码不一致。", "New passwords do not match.")
                else -> ""
            }
            if (pwHint.isEmpty()) {
                val current = currentPw
                val new = newPw
                currentPw = ""
                newPw = ""
                confirmPw = ""
                actions.changePassword(current, new)
            }
        }

        Spacer(Modifier.height(18.dp))
        Text(
            tr("二次验证（动态验证码）", "Two-factor (authenticator code)"),
            style = FlinkType.CardTitle,
        )
        Spacer(Modifier.height(8.dp))
        when {
            security.totpSecret != null -> {
                Row {
                    if (security.totpQrRows.isNotEmpty()) {
                        QrCanvas(security.totpQrRows, sizeDp = 132)
                        Spacer(Modifier.width(16.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr(
                                "用验证器 App 扫码，或手动输入下方密钥，然后填 6 位动态验证码确认。",
                                "Scan with your authenticator app or enter the secret manually, then confirm with the 6-digit code.",
                            ),
                            style = FlinkType.Small,
                            color = FlinkColors.Secondary,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                security.totpSecret,
                                style = FlinkType.BodyStrong,
                                modifier = Modifier.weight(1f),
                            )
                            CopyButton(security.totpSecret)
                        }
                        Spacer(Modifier.height(10.dp))
                        var totpCode by remember { mutableStateOf("") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CenterField(
                                value = totpCode,
                                onValueChange = {
                                    totpCode = it.filter { c -> c.isDigit() }
                                        .take(6)
                                },
                                placeholder = tr("6 位动态验证码", "6-digit code"),
                                modifier = Modifier.width(200.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            PrimarySmallButton(
                                tr("确认开启", "Confirm & enable"),
                                enabled = !busy && totpCode.length == 6,
                            ) { actions.verifyTotp(totpCode) }
                            Spacer(Modifier.width(10.dp))
                            GhostButton(tr("取消", "Cancel"), enabled = !busy) {
                                actions.cancelTotpSetup()
                            }
                        }
                    }
                }
            }
            security.mfaEnabled == true -> {
                var confirmingDisable by remember { mutableStateOf(false) }
                Text(
                    tr(
                        "二次验证已开启，登录时需要动态验证码。",
                        "Two-factor is on; sign-in requires an authenticator code.",
                    ),
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                )
                Spacer(Modifier.height(10.dp))
                if (confirmingDisable) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimarySmallButton(
                            tr("确定关闭二次验证", "Yes, turn off 2FA"),
                            enabled = !busy,
                        ) {
                            confirmingDisable = false
                            actions.disableTotp()
                        }
                        GhostButton(tr("不关闭", "Keep on"), enabled = !busy) {
                            confirmingDisable = false
                        }
                    }
                } else {
                    GhostButton(tr("关闭二次验证", "Turn off 2FA"), enabled = !busy) {
                        confirmingDisable = true
                    }
                }
            }
            else -> {
                Text(
                    tr(
                        "开启后登录需要验证器 App 的动态验证码，账号更安全。",
                        "When on, sign-in requires an authenticator code.",
                    ),
                    style = FlinkType.Small,
                    color = FlinkColors.Secondary,
                )
                Spacer(Modifier.height(10.dp))
                PrimarySmallButton(
                    if (center.busyAction == "totp-associate") {
                        tr("生成中…", "Generating…")
                    } else {
                        tr("开启二次验证", "Enable two-factor")
                    },
                    enabled = !busy && security.loaded,
                ) { actions.associateTotp() }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            tr(
                "退出登录只清除本机保存的登录状态；服务端暂不支持查看登录设备或远程注销其他设备。",
                "Sign-out clears this device only; the server does not support device lists or remote sign-out yet.",
            ),
            style = FlinkType.Small,
            color = FlinkColors.Secondary,
        )
    }
}

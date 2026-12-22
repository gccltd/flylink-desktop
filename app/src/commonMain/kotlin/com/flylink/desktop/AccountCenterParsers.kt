package com.flylink.desktop

import com.flylink.shared.core.account.parseIso8601ToEpochMs
import com.flylink.shared.core.ipc.Json

/**
 * Parsers for the formal read/write surface projections, shaped
 * from the Portal clients that already consume them in production
 * (commerce-client.ts, portal-recharge-client.ts, wallet-client
 * adaptation in user-portal-http.ts, giftcard-client.ts,
 * referral-client.ts). Tolerant of extra fields (the Worker may
 * add projections), strict about the fields the UI renders:
 * a malformed row fails the whole section load honestly instead
 * of rendering invented numbers.
 *
 * Every parser returns null on a shape it cannot trust; callers
 * surface a retryable section error. Payment URLs and claim codes
 * pass through only inside their model objects, never into logs
 * or error messages.
 */

private fun rootMap(body: String): Map<*, *>? =
    runCatching { Json.parse(body) }.getOrNull() as? Map<*, *>

private fun Map<*, *>.str(key: String): String? =
    (this[key] as? String)?.takeIf { it.isNotBlank() }

private fun Map<*, *>.long(key: String): Long? = when (val v = this[key]) {
    is Long -> v
    is Int -> v.toLong()
    is Double -> if (v.isFinite() && v == v.toLong().toDouble()) v.toLong() else null
    else -> null
}

private fun Map<*, *>.map(key: String): Map<*, *>? = this[key] as? Map<*, *>

private fun Map<*, *>.list(key: String): List<*>? = this[key] as? List<*>

private fun Map<*, *>.epochMs(key: String): Long? =
    str(key)?.let { parseIso8601ToEpochMs(it) }

private fun localized(map: Map<*, *>?, key: String): Pair<String, String>? {
    val value = map?.map(key) ?: return null
    val zh = value.str("zh") ?: return null
    val en = value.str("en") ?: zh
    return zh to en
}

private fun parseOffer(raw: Map<*, *>): CatalogOffer? {
    val offerRef = raw.str("offerRef") ?: return null
    val category = raw.str("category") ?: return null
    if (category != "plan" && category != "data_pack") return null
    val title = localized(raw, "title") ?: return null
    val summary = localized(raw, "summary") ?: ("" to "")
    val baseCoinUnits = raw.long("baseCoinUnits")?.takeIf { it > 0 } ?: return null
    val delivery = raw.map("delivery") ?: return null
    return CatalogOffer(
        offerRef = offerRef,
        category = category,
        titleZh = title.first,
        titleEn = title.second,
        summaryZh = summary.first,
        summaryEn = summary.second,
        baseCoinUnits = baseCoinUnits,
        durationDays = delivery.long("durationDays"),
        monthlyTrafficGb = delivery.long("monthlyTrafficGb"),
        trafficGb = delivery.long("trafficGb"),
        neverExpires = delivery["neverExpires"] as? Boolean ?: false,
        discountBasisPoints = delivery.long("discountBasisPoints"),
    )
}

/** GET catalog/offers -> {offers:[...]} */
fun parseCatalogOffers(body: String): List<CatalogOffer>? {
    val rows = rootMap(body)?.list("offers") ?: return null
    return rows.map { row ->
        parseOffer(row as? Map<*, *> ?: return null) ?: return null
    }
}

/** GET catalog/offers/{ref} -> {offer:{...}} */
fun parseCatalogOffer(body: String): CatalogOffer? =
    rootMap(body)?.map("offer")?.let { parseOffer(it) }

/** POST checkout/quote -> {quote:{...}} */
fun parseCheckoutQuote(body: String): CheckoutQuote? {
    val raw = rootMap(body)?.map("quote") ?: return null
    val quoteRef = raw.str("quoteRef") ?: return null
    val offer = raw.map("offer")?.let { parseOffer(it) } ?: return null
    val amountUnits = raw.long("amountUnits")?.takeIf { it > 0 } ?: return null
    val availability = raw.str("purchaseAvailability") ?: return null
    if (availability != "available" && availability != "insufficient_balance") {
        return null
    }
    val planSwitch = raw.map("planSwitch")
    return CheckoutQuote(
        quoteRef = quoteRef,
        offer = offer,
        amountUnits = amountUnits,
        purchaseAvailability = availability,
        shortfallUnits = raw.long("shortfallUnits") ?: 0,
        expiresAtEpochMs = raw.epochMs("expiresAt"),
        planSwitchKind = planSwitch?.str("kind"),
        planSwitchEffectiveAtEpochMs = planSwitch?.epochMs("effectiveAt"),
    )
}

private fun parseCommerceOrder(raw: Map<*, *>): CommerceOrder? {
    val orderRef = raw.str("orderRef") ?: return null
    val offer = raw.map("offer")?.let { parseOffer(it) } ?: return null
    val amountUnits = raw.long("amountUnits") ?: return null
    val paymentStatus = raw.str("paymentStatus") ?: return null
    val fulfillment = raw.map("fulfillment")?.str("status") ?: "not_requested"
    return CommerceOrder(
        orderRef = orderRef,
        offerTitleZh = offer.titleZh,
        offerTitleEn = offer.titleEn,
        amountUnits = amountUnits,
        paymentStatus = paymentStatus,
        fulfillmentStatus = fulfillment,
        cancelUntilEpochMs = raw.epochMs("cancelUntil"),
        createdAtEpochMs = raw.epochMs("createdAt"),
    )
}

data class CommerceOrderPage(
    val orders: List<CommerceOrder>,
    val nextCursorCreatedAt: String?,
    val nextCursorOrderRef: String?,
)

/** GET me/commerce/orders -> {orders:[...], nextCursor:{...}|null} */
fun parseCommerceOrders(body: String): CommerceOrderPage? {
    val root = rootMap(body) ?: return null
    val rows = root.list("orders") ?: return null
    val orders = rows.map { row ->
        parseCommerceOrder(row as? Map<*, *> ?: return null) ?: return null
    }
    val cursor = root.map("nextCursor")
    return CommerceOrderPage(
        orders = orders,
        nextCursorCreatedAt = cursor?.str("afterCreatedAt"),
        nextCursorOrderRef = cursor?.str("afterOrderRef"),
    )
}

/** POST checkout/confirm|cancel, GET commerce/orders/{ref} -> {order:{...}} */
fun parseCommerceOrder(body: String): CommerceOrder? =
    rootMap(body)?.map("order")?.let { parseCommerceOrder(it) }

/** GET recharge/offers -> {offers:[...]} */
fun parseRechargeOffers(body: String): List<RechargeOffer>? {
    val rows = rootMap(body)?.list("offers") ?: return null
    return rows.map { row ->
        val raw = row as? Map<*, *> ?: return null
        RechargeOffer(
            offerRef = raw.str("offerRef") ?: return null,
            paidCoinUnits = raw.long("paidCoinUnits")?.takeIf { it > 0 }
                ?: return null,
            amountMinor = raw.long("amountMinor")?.takeIf { it > 0 }
                ?: return null,
            currency = raw.str("currency") ?: return null,
            currencyExponent = (raw.long("currencyExponent") ?: 2)
                .toInt().coerceIn(0, 3),
            paymentMethods = raw.list("paymentMethods")
                ?.mapNotNull { it as? String } ?: emptyList(),
        )
    }
}

/**
 * Payment-entry trust, mirroring Portal: the aggregate cashier is
 * served only from agent-control.flinkvpn.com/pay/recharge/… and
 * channel entries only from the XSD origin. A look-alike URL must
 * never reach the QR code, because both payment apps would scan
 * it. Isolated backends may issue entries on their own origin;
 * the caller passes that origin as the one extra trust root.
 */
fun trustedPayUrl(
    aggregateUrl: String?,
    channelUrl: String?,
    isolatedOrigin: String?,
): String? {
    fun httpsNoUserInfo(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val rest = url.removePrefix("https://")
        val authority = rest.substringBefore('/').substringBefore('?')
        return authority.isNotEmpty() && '@' !in authority && '#' !in url
    }
    if (aggregateUrl != null && httpsNoUserInfo(aggregateUrl)) {
        val ok = aggregateUrl.startsWith(
            "https://agent-control.flinkvpn.com/pay/recharge/",
        ) || (isolatedOrigin != null &&
            aggregateUrl.startsWith("$isolatedOrigin/pay/recharge/"))
        if (ok) return aggregateUrl
    }
    if (channelUrl != null && httpsNoUserInfo(channelUrl)) {
        val ok = channelUrl.startsWith("https://www.xsd8866.com/") ||
            channelUrl == "https://www.xsd8866.com" ||
            (isolatedOrigin != null &&
                (channelUrl.startsWith("$isolatedOrigin/") ||
                    channelUrl == isolatedOrigin))
        if (ok) return channelUrl
    }
    return null
}

private fun parseRechargeOrder(
    raw: Map<*, *>,
    isolatedOrigin: String?,
): RechargeOrder? {
    val orderRef = raw.str("orderRef") ?: return null
    val status = raw.str("status") ?: return null
    if (status !in RechargeOrder.ACTIVE_STATUSES &&
        status !in RechargeOrder.TERMINAL_STATUSES
    ) {
        return null
    }
    val nextAction = raw.map("nextAction")
    val payUrl = if (nextAction == null) {
        null
    } else {
        trustedPayUrl(
            aggregateUrl = nextAction.str("aggregateUrl"),
            channelUrl = nextAction.str("url"),
            isolatedOrigin = isolatedOrigin,
        )
    }
    return RechargeOrder(
        orderRef = orderRef,
        offerRef = raw.str("offerRef") ?: "",
        expectedPaidCoinUnits = raw.long("expectedPaidCoinUnits") ?: 0,
        amountMinor = raw.long("amountMinor") ?: 0,
        currency = raw.str("currency") ?: "CNY",
        currencyExponent = (raw.long("currencyExponent") ?: 2)
            .toInt().coerceIn(0, 3),
        paymentMethod = raw.str("paymentMethod") ?: "",
        status = status,
        payUrl = payUrl,
        payExpiresAtEpochMs = nextAction?.epochMs("expiresAt"),
        expiresAtEpochMs = raw.epochMs("expiresAt"),
        createdAtEpochMs = raw.epochMs("createdAt"),
    )
}

/** GET me/recharge/orders -> {recharges:[...]} */
fun parseRechargeOrders(
    body: String,
    isolatedOrigin: String? = null,
): List<RechargeOrder>? {
    val rows = rootMap(body)?.list("recharges") ?: return null
    return rows.map { row ->
        parseRechargeOrder(row as? Map<*, *> ?: return null, isolatedOrigin)
            ?: return null
    }
}

/** POST/GET me/recharge/orders[/{ref}] -> {recharge:{order:{...}}} */
fun parseRechargeOrder(
    body: String,
    isolatedOrigin: String? = null,
): RechargeOrder? =
    rootMap(body)?.map("recharge")?.map("order")
        ?.let { parseRechargeOrder(it, isolatedOrigin) }

/**
 * GET me/wallet raw Worker shape:
 * {wallet:{status,version}|null, balances:[{coinType,
 * availableUnits, heldUnits, pendingUnits?}]} — adapted exactly
 * like Portal's BFF adaptation, including pendingUnits staying
 * null (rendered "—") when the projection omits it.
 */
fun parseWallet(body: String): WalletSummary? {
    val root = rootMap(body) ?: return null
    if (!root.containsKey("balances")) return null
    val wallet = root.map("wallet")
    var paid = 0L
    var bonus = 0L
    var reward = 0L
    var spendable = 0L
    var held = 0L
    var pending: Long? = 0L
    val rows = root.list("balances") ?: return null
    for (row in rows) {
        val entry = row as? Map<*, *> ?: return null
        val available = entry.long("availableUnits") ?: return null
        val heldUnits = entry.long("heldUnits") ?: 0
        when (entry.str("coinType")) {
            "paid_coins" -> paid = available
            "bonus_coins" -> bonus = available
            "reward_coins" -> reward = available
            else -> continue
        }
        spendable += available
        held += heldUnits
        val entryPending = entry.long("pendingUnits")
        pending = if (pending == null || entryPending == null) {
            null
        } else {
            pending + entryPending
        }
    }
    return WalletSummary(
        status = wallet?.str("status") ?: "not_created",
        paidCoins = paid,
        bonusCoins = bonus,
        rewardCoins = reward,
        spendableUnits = spendable,
        heldUnits = held,
        pendingUnits = pending,
    )
}

data class WalletLedgerPage(
    val entries: List<WalletLedgerEntry>,
    val nextCursorOccurredAt: String?,
    val nextCursorEntryRef: String?,
)

/** Signed total delta per ledger operation (Portal adaptation). */
fun ledgerTotalDelta(operation: String, amountUnits: Long): Long? =
    when (operation) {
        "credit" -> amountUnits
        "pending_to_reversed", "available_to_reversed",
        "available_to_expired", "giftcard_purchase_debit",
        "held_to_consumed", "held_to_expired" -> -amountUnits
        "pending_to_available", "available_to_held",
        "held_to_available" -> 0L
        else -> null
    }

/** GET me/wallet/ledger -> {entries:[...], nextCursor:{...}|null} */
fun parseWalletLedger(body: String): WalletLedgerPage? {
    val root = rootMap(body) ?: return null
    val rows = root.list("entries") ?: return null
    val entries = rows.map { row ->
        val raw = row as? Map<*, *> ?: return null
        val operation = raw.str("operation") ?: raw.str("category")
            ?: return null
        val amount = raw.long("amountUnits") ?: return null
        WalletLedgerEntry(
            entryRef = raw.str("entryRef") ?: return null,
            operation = operation,
            coinType = raw.str("coinType") ?: return null,
            amountUnits = amount,
            totalDeltaUnits = raw.long("totalDeltaUnits")
                ?: ledgerTotalDelta(operation, amount),
            relatedOrderRef = raw.str("orderRef")
                ?: raw.str("relatedOrderRef"),
            occurredAtEpochMs = raw.epochMs("occurredAt"),
        )
    }
    val cursor = root.map("nextCursor")
    return WalletLedgerPage(
        entries = entries,
        nextCursorOccurredAt = cursor?.str("afterOccurredAt"),
        nextCursorEntryRef = cursor?.str("afterEntryRef"),
    )
}

/** POST giftcard/preview -> {preview:{...}} */
fun parseGiftPreview(body: String): GiftPreview? {
    val raw = rootMap(body)?.map("preview") ?: return null
    val kind = raw.str("kind") ?: return null
    if (kind != "coins" && kind != "subscription") return null
    return GiftPreview(
        kind = kind,
        title = raw.str("title") ?: return null,
        claimEndAtEpochMs = raw.epochMs("claimEndAt"),
        amountUnits = raw.long("amountUnits"),
        plan = raw.str("plan"),
        monthlyTrafficGb = raw.long("monthlyTrafficGb"),
        durationDays = raw.long("durationDays"),
    )
}

/** POST me/giftcard/redeem -> {redemption:{...}} */
fun parseGiftRedemption(body: String): GiftRedemption? {
    val raw = rootMap(body)?.map("redemption") ?: return null
    return GiftRedemption(
        status = raw.str("status") ?: return null,
        kind = raw.str("kind"),
        title = raw.str("title"),
        amountUnits = raw.long("amountUnits"),
        replayed = raw["replayed"] as? Boolean ?: false,
    )
}

data class GiftPurchaseResult(
    val purchaseRef: String,
    val code: String,
    val priceCoins: Long?,
    val claimEndAtEpochMs: Long?,
    val status: String,
) {
    override fun toString(): String =
        "GiftPurchaseResult(purchaseRef=$purchaseRef, code=[REDACTED])"
}

/** POST me/giftcard/purchase|my-gifts/{ref}/reissue -> {purchase:{...}} */
fun parseGiftPurchase(body: String): GiftPurchaseResult? {
    val raw = rootMap(body)?.map("purchase") ?: return null
    val code = raw.str("code") ?: return null
    if (!GIFTCARD_CODE_PATTERN.matches(code)) return null
    return GiftPurchaseResult(
        purchaseRef = raw.str("purchaseRef") ?: return null,
        code = code,
        priceCoins = raw.long("priceCoins"),
        claimEndAtEpochMs = raw.epochMs("claimEndAt"),
        status = raw.str("status") ?: "",
    )
}

data class MyGiftsResult(
    val items: List<MyGift>,
    val sent: Long?,
    val pending: Long?,
    val claimed: Long?,
)

/** GET me/giftcard/my-gifts -> {items:[...], stats:{...}} */
fun parseMyGifts(body: String): MyGiftsResult? {
    val root = rootMap(body) ?: return null
    val rows = root.list("items") ?: return null
    val items = rows.map { row ->
        val raw = row as? Map<*, *> ?: return null
        MyGift(
            purchaseRef = raw.str("purchaseRef") ?: return null,
            title = raw.str("title") ?: return null,
            priceCoins = raw.long("priceCoins") ?: 0,
            status = raw.str("status") ?: "",
            claimEndAtEpochMs = raw.epochMs("claimEndAt"),
            createdAtEpochMs = raw.epochMs("createdAt"),
            claimedAtEpochMs = raw.epochMs("claimedAt"),
        )
    }
    val stats = root.map("stats")
    return MyGiftsResult(
        items = items,
        sent = stats?.long("sent"),
        pending = stats?.long("pending"),
        claimed = stats?.long("claimed"),
    )
}

/** GET me/referral/profile / POST me/referral/link -> {profile:{...}} */
fun parseReferralProfile(body: String): ReferralProfile? {
    val raw = rootMap(body)?.map("profile") ?: return null
    val eligible = raw["eligible"] as? Boolean ?: return null
    val linkPath = raw.str("linkPath")
    // Only the validated same-origin path shape becomes a link;
    // a server-supplied absolute URL is never trusted here.
    val link = linkPath
        ?.takeIf { REFERRAL_LINK_PATH.matches(it) }
        ?.let { "https://flinkvpn.com$it" }
    val policy = raw.map("policy")
    return ReferralProfile(
        eligible = eligible,
        link = link,
        rateBps = policy?.long("rateBps"),
        attributionDays = raw.long("attributionDays")
            ?: policy?.long("attributionDays"),
    )
}

/** GET me/referral/performance -> {performance:{...}} */
fun parseReferralPerformance(body: String): ReferralPerformance? {
    val raw = rootMap(body)?.map("performance") ?: return null
    return ReferralPerformance(
        registrations = raw.long("registrations") ?: return null,
        firstRechargeConversions = raw.long("firstRechargeConversions")
            ?: return null,
        creditedFirstRechargeCoins = raw.long("creditedFirstRechargeCoins")
            ?: 0,
        pendingRewardCoins = raw.long("pendingRewardCoins") ?: 0,
        availableRewardCoins = raw.long("availableRewardCoins") ?: 0,
        reconciliationRequired =
            raw["reconciliationRequired"] as? Boolean ?: false,
    )
}

/** Gift-card claim code shape (Portal GIFTCARD_CODE_PATTERN). */
val GIFTCARD_CODE_PATTERN = Regex("^[A-Za-z0-9_-]{32}$")

private val REFERRAL_LINK_PATH = Regex("^/r/[A-Za-z0-9_-]{32}$")

/**
 * Extract the machine error code from a write-surface error body
 * ({error:"code"} or {error:{code:"..."}}). Returns null when the
 * body carries no code; the code is the only part ever surfaced.
 */
fun parseErrorCode(body: String): String? {
    val root = rootMap(body) ?: return null
    return when (val error = root["error"]) {
        is String -> error.takeIf { it.isNotBlank() }
        is Map<*, *> -> error.str("code")
        else -> null
    }
}

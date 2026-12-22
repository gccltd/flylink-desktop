package com.flylink.desktop

/**
 * Account-center (账户中心全集成) display models. Every value here
 * comes from a real server projection parsed in
 * AccountCenterParsers.kt, or is an honest null/empty state.
 * Nothing is copied from the concept image's example data, and
 * prices are never hard-coded: offers render only what the
 * catalog/recharge projections returned.
 *
 * Secrets never live in these models except the two the user must
 * see once to use them: a purchased/reissued gift-card claim code
 * ([GiftClaim]) and a TOTP enrollment secret ([SecurityState]).
 * Both are memory-only UI state, cleared on demand, sign-out and
 * account switch, and are never logged or persisted.
 */

/** One catalog offer (plan or data pack) from the server. */
data class CatalogOffer(
    val offerRef: String,
    val category: String, // plan | data_pack
    val titleZh: String,
    val titleEn: String,
    val summaryZh: String,
    val summaryEn: String,
    /** Price in Coins, server value. */
    val baseCoinUnits: Long,
    val durationDays: Long?,
    val monthlyTrafficGb: Long?,
    val trafficGb: Long?,
    val neverExpires: Boolean,
    val discountBasisPoints: Long?,
) {
    fun title(): String = tr(titleZh, titleEn)
    fun summary(): String = tr(summaryZh, summaryEn)
}

/** Checkout quote: the server-priced preview before confirm. */
data class CheckoutQuote(
    val quoteRef: String,
    val offer: CatalogOffer,
    val amountUnits: Long,
    /** available | insufficient_balance */
    val purchaseAvailability: String,
    val shortfallUnits: Long,
    val expiresAtEpochMs: Long?,
    /** renewal/upgrade/downgrade kind when the server projects one. */
    val planSwitchKind: String?,
    val planSwitchEffectiveAtEpochMs: Long?,
) {
    val available: Boolean get() = purchaseAvailability == "available"
}

/** One recharge (真金 → Coins) offer from the server. */
data class RechargeOffer(
    val offerRef: String,
    val paidCoinUnits: Long,
    val amountMinor: Long,
    val currency: String,
    val currencyExponent: Int,
    /** Server-projected methods; desktop offers alipay/wechat only. */
    val paymentMethods: List<String>,
) {
    /** Display price, e.g. ¥50.00 for CNY minor units. */
    fun priceLabel(): String {
        val divisor = when (currencyExponent) {
            0 -> 1L
            1 -> 10L
            2 -> 100L
            3 -> 1000L
            else -> 100L
        }
        val whole = amountMinor / divisor
        val frac = (amountMinor % divisor).toString()
            .padStart(currencyExponent.coerceIn(0, 3), '0')
        val symbol = when (currency) {
            "CNY" -> "¥"
            "USD" -> "$"
            else -> "$currency "
        }
        return if (currencyExponent == 0) {
            "$symbol$whole"
        } else {
            "$symbol$whole.$frac"
        }
    }
}

/**
 * One recharge order. [payUrl] is the scannable payload the server
 * issued (aggregate cashier URL preferred over the channel URL);
 * it is a payment capability: shown only as a QR code, never as
 * text, never logged, never persisted.
 */
class RechargeOrder(
    val orderRef: String,
    val offerRef: String,
    val expectedPaidCoinUnits: Long,
    val amountMinor: Long,
    val currency: String,
    val currencyExponent: Int,
    val paymentMethod: String,
    val status: String,
    val payUrl: String?,
    val payExpiresAtEpochMs: Long?,
    val expiresAtEpochMs: Long?,
    val createdAtEpochMs: Long?,
) {
    override fun toString(): String =
        "RechargeOrder(ref=$orderRef, status=$status, payUrl=[REDACTED])"

    val terminal: Boolean get() = status in TERMINAL_STATUSES
    val credited: Boolean get() = status == "credited"

    companion object {
        val TERMINAL_STATUSES = setOf(
            "credited", "failed_no_charge", "expired",
            "reconciliation_required",
        )
        val ACTIVE_STATUSES = setOf(
            "created", "entry_ready", "pending", "payment_verified",
        )
    }
}

/** Wallet summary; [pendingUnits] null renders "—", never 0. */
data class WalletSummary(
    val status: String, // not_created | active | frozen | closed
    val paidCoins: Long,
    val bonusCoins: Long,
    val rewardCoins: Long,
    val spendableUnits: Long,
    val heldUnits: Long,
    val pendingUnits: Long?,
)

data class WalletLedgerEntry(
    val entryRef: String,
    val operation: String,
    val coinType: String,
    val amountUnits: Long,
    /** Signed total delta when the operation maps to one, else null. */
    val totalDeltaUnits: Long?,
    val relatedOrderRef: String?,
    val occurredAtEpochMs: Long?,
)

/** One commerce (套餐) order. */
data class CommerceOrder(
    val orderRef: String,
    val offerTitleZh: String,
    val offerTitleEn: String,
    val amountUnits: Long,
    val paymentStatus: String,
    val fulfillmentStatus: String,
    val cancelUntilEpochMs: Long?,
    val createdAtEpochMs: Long?,
) {
    fun title(): String = tr(offerTitleZh, offerTitleEn)

    /** Cancel is offered only inside the server cancel window. */
    fun cancellable(nowEpochMs: Long): Boolean =
        paymentStatus in setOf("held", "capture_pending") &&
            cancelUntilEpochMs != null && nowEpochMs < cancelUntilEpochMs
}

/** Merged order row (commerce + recharge), newest first. */
sealed interface CenterOrder {
    val orderRef: String
    val createdAtEpochMs: Long?

    data class Commerce(val order: CommerceOrder) : CenterOrder {
        override val orderRef: String get() = order.orderRef
        override val createdAtEpochMs: Long? get() = order.createdAtEpochMs
    }

    data class Recharge(val order: RechargeOrder) : CenterOrder {
        override val orderRef: String get() = order.orderRef
        override val createdAtEpochMs: Long? get() = order.createdAtEpochMs
    }
}

/** Merge the two order families like Portal does: one list, newest first. */
fun mergeCenterOrders(
    commerce: List<CommerceOrder>,
    recharge: List<RechargeOrder>,
): List<CenterOrder> =
    (commerce.map { CenterOrder.Commerce(it) } +
        recharge.map { CenterOrder.Recharge(it) })
        .sortedWith(
            compareByDescending<CenterOrder> { it.createdAtEpochMs ?: Long.MIN_VALUE }
                .thenByDescending { it.orderRef },
        )

data class GiftPreview(
    val kind: String, // coins | subscription
    val title: String,
    val claimEndAtEpochMs: Long?,
    val amountUnits: Long?,
    val plan: String?,
    val monthlyTrafficGb: Long?,
    val durationDays: Long?,
)

data class GiftRedemption(
    val status: String,
    val kind: String?,
    val title: String?,
    val amountUnits: Long?,
    val replayed: Boolean,
) {
    val credited: Boolean get() = status == "credited"
}

data class MyGift(
    val purchaseRef: String,
    val title: String,
    val priceCoins: Long,
    val status: String,
    val claimEndAtEpochMs: Long?,
    val createdAtEpochMs: Long?,
    val claimedAtEpochMs: Long?,
)

/**
 * A claim code the user just bought or reissued. Memory only;
 * whoever holds the claim link can claim, so the UI shows it
 * behind an explicit purchase/reissue result and offers copy +
 * clear. Never logged, never persisted, never in a screenshot
 * fixture with a real value.
 */
class GiftClaim(
    val purchaseRef: String,
    val code: String,
    val claimLink: String,
    val priceCoins: Long?,
    val claimEndAtEpochMs: Long?,
    /** QR module rows ("1" = dark) for the claim link, if encoded. */
    val qrRows: List<String> = emptyList(),
) {
    override fun toString(): String =
        "GiftClaim(purchaseRef=$purchaseRef, code=[REDACTED])"
}

data class ReferralProfile(
    val eligible: Boolean,
    /** Full share link (flinkvpn.com/r/…), null until created. */
    val link: String?,
    /** Reward rate in basis points; null = server did not project it. */
    val rateBps: Long?,
    val attributionDays: Long?,
)

data class ReferralPerformance(
    val registrations: Long,
    val firstRechargeConversions: Long,
    val creditedFirstRechargeCoins: Long,
    val pendingRewardCoins: Long,
    val availableRewardCoins: Long,
    val reconciliationRequired: Boolean,
)

/** Account-security facts from Cognito GetUser; null = unknown. */
data class SecurityState(
    val emailVerified: Boolean? = null,
    val mfaEnabled: Boolean? = null,
    val loaded: Boolean = false,
    /** Enrollment secret shown once during TOTP setup; memory only. */
    val totpSecret: String? = null,
    val totpQrRows: List<String> = emptyList(),
) {
    override fun toString(): String =
        "SecurityState(emailVerified=$emailVerified, mfaEnabled=$mfaEnabled, " +
            "loaded=$loaded, totpSecret=[REDACTED])"
}

/** Which account-center section a load/error belongs to. */
enum class CenterSection {
    OFFERS, RECHARGE_OFFERS, WALLET, ORDERS, GIFTS, REFERRAL, SECURITY,
}

/**
 * Whole account-center snapshot. [loading] / [errors] are per
 * section so one failing endpoint never blanks the page; every
 * section keeps its last good data and offers retry.
 */
data class AccountCenterState(
    val offers: List<CatalogOffer> = emptyList(),
    val rechargeOffers: List<RechargeOffer> = emptyList(),
    val wallet: WalletSummary? = null,
    val ledger: List<WalletLedgerEntry> = emptyList(),
    val ledgerHasMore: Boolean = false,
    val commerceOrders: List<CommerceOrder> = emptyList(),
    val rechargeOrders: List<RechargeOrder> = emptyList(),
    val ordersHasMore: Boolean = false,
    val myGifts: List<MyGift> = emptyList(),
    val giftStatsSent: Long? = null,
    val giftStatsPending: Long? = null,
    val giftStatsClaimed: Long? = null,
    val referralProfile: ReferralProfile? = null,
    val referralPerformance: ReferralPerformance? = null,
    val security: SecurityState = SecurityState(),
    /** Sections with a load in flight. */
    val loading: Set<CenterSection> = emptySet(),
    /** Per-section plain-language load errors (retryable). */
    val errors: Map<CenterSection, String> = emptyMap(),
    /** True once a full load finished (success or per-section error). */
    val loadedOnce: Boolean = false,
    val loadedAtEpochMs: Long? = null,
    /** Write action in flight, e.g. "quote", "recharge", "redeem". */
    val busyAction: String? = null,
    /** Plain-language result of the last write action. */
    val actionMessage: String? = null,
    val actionError: String? = null,
    /** Pending checkout quote awaiting explicit confirm. */
    val quote: CheckoutQuote? = null,
    /** Active (non-terminal) recharge order being polled, if any. */
    val activeRecharge: RechargeOrder? = null,
    /** QR module rows for [activeRecharge]'s pay URL. */
    val rechargeQrRows: List<String> = emptyList(),
    val giftPreview: GiftPreview? = null,
    val lastRedemption: GiftRedemption? = null,
    val giftClaim: GiftClaim? = null,
) {
    val orders: List<CenterOrder>
        get() = mergeCenterOrders(commerceOrders, rechargeOrders)

    override fun toString(): String =
        "AccountCenterState(offers=${offers.size}, " +
            "rechargeOffers=${rechargeOffers.size}, wallet=$wallet, " +
            "orders=${commerceOrders.size}+${rechargeOrders.size}, " +
            "gifts=${myGifts.size}, busy=$busyAction, " +
            "activeRecharge=${activeRecharge?.status}, claim=[REDACTED])"
}

/**
 * Actions the account-center page can invoke. The host wires these
 * to the controller; render tests use the no-op default. Write
 * actions are explicit user intents only — nothing here fires on
 * composition except [load].
 */
data class AccountCenterActions(
    val load: (force: Boolean) -> Unit = {},
    val quote: (offerRef: String) -> Unit = {},
    val confirmQuote: () -> Unit = {},
    val dismissQuote: () -> Unit = {},
    val cancelOrder: (orderRef: String) -> Unit = {},
    val loadMoreOrders: () -> Unit = {},
    val createRecharge: (offerRef: String, paymentMethod: String) -> Unit = { _, _ -> },
    val dismissRecharge: () -> Unit = {},
    val previewGift: (code: String) -> Unit = {},
    val redeemGift: (code: String) -> Unit = {},
    val purchaseGift: (offerRef: String, themeId: String) -> Unit = { _, _ -> },
    val reissueGift: (purchaseRef: String) -> Unit = {},
    val giftEmail: (code: String, email: String, message: String) -> Unit =
        { _, _, _ -> },
    val clearGiftClaim: () -> Unit = {},
    val createReferralLink: () -> Unit = {},
    val loadMoreLedger: () -> Unit = {},
    val changePassword: (current: String, new: String) -> Unit = { _, _ -> },
    val associateTotp: () -> Unit = {},
    val verifyTotp: (code: String) -> Unit = {},
    val disableTotp: () -> Unit = {},
    val cancelTotpSetup: () -> Unit = {},
)

/** Coins display: integer units as-is, grouped, never invented decimals. */
fun formatCoins(units: Long?): String {
    if (units == null) return "—"
    val negative = units < 0
    val digits = kotlin.math.abs(units).toString()
    val grouped = StringBuilder()
    for ((index, ch) in digits.withIndex()) {
        if (index > 0 && (digits.length - index) % 3 == 0) grouped.append(',')
        grouped.append(ch)
    }
    return (if (negative) "-" else "") + grouped.toString()
}

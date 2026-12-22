package com.flylink.desktop

import com.flylink.desktop.account.AccountCenterApi
import com.flylink.desktop.account.AccountController
import com.flylink.desktop.account.AuthGateway
import com.flylink.desktop.account.AuthOutcome
import com.flylink.desktop.account.AuthTokens
import com.flylink.desktop.account.CenterApiException
import com.flylink.desktop.account.PortalApi
import com.flylink.desktop.account.SecurityInfo
import com.flylink.desktop.account.qrRows
import com.flylink.shared.core.account.MemorySecureSessionStore
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.SubscriptionSnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OFFER_JSON = """
{"offerRef":"plan-100","offerVersionRef":"v1","category":"plan",
 "title":{"zh":"100GB 月付","en":"100GB Monthly"},
 "summary":{"zh":"每月 100GB","en":"100GB per month"},
 "importantNotices":{"zh":[],"en":[]},"baseCoinUnits":30,
 "referencePrice":{"currency":"CNY","amountMinor":3000},
 "acceptedCoinTypes":["paid_coins","bonus_coins","reward_coins"],
 "delivery":{"kind":"subscription_plan","durationDays":30,
 "monthlyTrafficGb":100,"trafficGb":null,"neverExpires":false,
 "discountBasisPoints":0}}
"""

class AccountCenterParsersTest {
    @Test
    fun catalogOfferParsesServerProjection() {
        val offers = parseCatalogOffers("""{"offers":[$OFFER_JSON]}""")
        assertNotNull(offers)
        assertEquals(1, offers.size)
        assertEquals(30L, offers[0].baseCoinUnits)
        assertEquals(100L, offers[0].monthlyTrafficGb)
        assertEquals("100GB 月付", offers[0].titleZh)
    }

    @Test
    fun quoteParsesAvailabilityAndShortfall() {
        val body = """{"quote":{"quoteRef":"q1","offer":$OFFER_JSON,
            "amountUnits":30,"appliedDiscountBasisPoints":0,
            "purchaseAvailability":"insufficient_balance",
            "shortfallUnits":12,"allocation":[],
            "balances":{"before":{"bonusCoins":0,"paidCoins":18,
            "rewardCoins":0,"heldCoins":0},"after":{"bonusCoins":0,
            "paidCoins":18,"rewardCoins":0,"heldCoins":0}},
            "expiresAt":"2026-12-22T10:00:00.000Z"}}"""
        val quote = parseCheckoutQuote(body)
        assertNotNull(quote)
        assertFalse(quote.available)
        assertEquals(12L, quote.shortfallUnits)
    }

    @Test
    fun walletPendingStaysNullWhenProjectionOmitsIt() {
        val body = """{"wallet":{"status":"active","version":3},
            "balances":[
              {"coinType":"paid_coins","availableUnits":100,"heldUnits":30},
              {"coinType":"bonus_coins","availableUnits":5,"heldUnits":0},
              {"coinType":"reward_coins","availableUnits":2,"heldUnits":0}]}"""
        val wallet = parseWallet(body)
        assertNotNull(wallet)
        assertEquals(107L, wallet.spendableUnits)
        assertEquals(30L, wallet.heldUnits)
        // Portal口径: absent pending is "—", never a synthesized 0.
        assertNull(wallet.pendingUnits)
        assertEquals("—", formatCoins(wallet.pendingUnits))
    }

    @Test
    fun walletNotCreatedAndPendingSum() {
        val empty = parseWallet("""{"wallet":null,"balances":[]}""")
        assertNotNull(empty)
        assertEquals("not_created", empty.status)
        val withPending = parseWallet(
            """{"wallet":{"status":"active","version":1},"balances":[
              {"coinType":"paid_coins","availableUnits":10,"heldUnits":0,
               "pendingUnits":4},
              {"coinType":"reward_coins","availableUnits":1,"heldUnits":0,
               "pendingUnits":6}]}""",
        )
        assertNotNull(withPending)
        assertEquals(10L, withPending.pendingUnits)
    }

    @Test
    fun ledgerDeltasMapByOperation() {
        assertEquals(50L, ledgerTotalDelta("credit", 50))
        assertEquals(-30L, ledgerTotalDelta("held_to_consumed", 30))
        assertEquals(0L, ledgerTotalDelta("available_to_held", 30))
        assertNull(ledgerTotalDelta("something_new", 30))
        val page = parseWalletLedger(
            """{"entries":[{"entryRef":"e1","operation":"credit",
              "coinType":"paid_coins","amountUnits":50,"orderRef":"o1",
              "occurredAt":"2026-12-22T09:00:00.000Z"}],
              "nextCursor":null}""",
        )
        assertNotNull(page)
        assertEquals(50L, page.entries[0].totalDeltaUnits)
        assertEquals("o1", page.entries[0].relatedOrderRef)
    }

    @Test
    fun ordersMergeNewestFirstAcrossFamilies() {
        val commerce = listOf(
            CommerceOrder(
                "c1", "套餐", "Plan", 30, "captured", "delivered",
                null, 1_000,
            ),
            CommerceOrder(
                "c2", "套餐", "Plan", 30, "captured", "delivered",
                null, 3_000,
            ),
        )
        val recharge = listOf(
            RechargeOrder(
                "r1", "offer", 50, 5000, "CNY", 2, "alipay",
                "credited", null, null, null, 2_000,
            ),
        )
        val merged = mergeCenterOrders(commerce, recharge)
        assertEquals(listOf("c2", "r1", "c1"), merged.map { it.orderRef })
    }

    @Test
    fun rechargePayUrlTrustRejectsLookAlikes() {
        assertEquals(
            "https://agent-control.flinkvpn.com/pay/recharge/abc?t=x",
            trustedPayUrl(
                "https://agent-control.flinkvpn.com/pay/recharge/abc?t=x",
                "https://evil.example.com/pay",
                null,
            ),
        )
        assertNull(
            trustedPayUrl(
                "https://agent-control.flinkvpn.com.evil.example.com/pay/recharge/abc",
                "https://www.xsd8866.com.evil.example.com/pay",
                null,
            ),
        )
        assertEquals(
            "https://www.xsd8866.com/pay/abc",
            trustedPayUrl(null, "https://www.xsd8866.com/pay/abc", null),
        )
        assertNull(trustedPayUrl(null, "http://www.xsd8866.com/pay", null))
    }

    @Test
    fun rechargeOrderParsesAggregateAndTerminalStates() {
        val body = """{"recharge":{"order":{
            "orderRef":"r1","offerRef":"o1","quoteVersion":1,
            "expectedPaidCoinUnits":50,"amountMinor":5000,
            "currency":"CNY","currencyExponent":2,"adapterKey":"xsd_v1",
            "paymentMethod":"alipay","status":"pending",
            "providerOrderRef":null,
            "nextAction":{"type":"redirect",
              "url":"https://www.xsd8866.com/pay/abc",
              "aggregateUrl":"https://agent-control.flinkvpn.com/pay/recharge/r1?t=tok",
              "expiresAt":"2026-12-22T11:00:00.000Z"},
            "walletOperationRef":null,"walletLotRef":null,
            "expiresAt":"2026-12-22T11:00:00.000Z",
            "createdAt":"2026-12-22T10:00:00.000Z",
            "updatedAt":"2026-12-22T10:00:00.000Z"}}}"""
        val order = parseRechargeOrder(body)
        assertNotNull(order)
        assertFalse(order.terminal)
        assertTrue(order.payUrl!!.contains("agent-control"))
        assertFalse(order.toString().contains("tok"))
    }

    @Test
    fun giftAndReferralParsers() {
        val preview = parseGiftPreview(
            """{"preview":{"kind":"coins","audience":"all",
              "title":"50 Coins 礼品卡",
              "claimEndAt":"2027-03-22T00:00:00.000Z",
              "amountUnits":50,"expiryDays":90,"plan":null,
              "monthlyTrafficGb":null,"durationDays":null}}""",
        )
        assertNotNull(preview)
        assertEquals(50L, preview.amountUnits)

        val profile = parseReferralProfile(
            """{"profile":{"eligible":true,
              "linkPath":"/r/0123456789abcdef0123456789abcdef",
              "policy":null,"attributionDays":null}}""",
        )
        assertNotNull(profile)
        assertEquals(
            "https://flinkvpn.com/r/0123456789abcdef0123456789abcdef",
            profile.link,
        )
        // Policy not projected: rate stays null, never synthesized.
        assertNull(profile.rateBps)

        val forged = parseReferralProfile(
            """{"profile":{"eligible":true,
              "linkPath":"https://evil.example.com/r/0123456789abcdef0123456789abcdef",
              "policy":null,"attributionDays":null}}""",
        )
        assertNotNull(forged)
        assertNull(forged.link)
    }

    @Test
    fun malformedProjectionsFailClosed() {
        assertNull(parseCatalogOffers("""{"offers":[{"offerRef":"x"}]}"""))
        assertNull(parseWallet("""{"nope":true}"""))
        assertNull(parseRechargeOrders("""{"recharges":[{"orderRef":"r"}]}"""))
        assertEquals(
            "quote_expired",
            parseErrorCode("""{"error":{"code":"quote_expired"}}"""),
        )
    }

    @Test
    fun qrEncoderProducesScannableShape() {
        val rows = qrRows("https://agent-control.flinkvpn.com/pay/recharge/test")
        assertNotNull(rows)
        assertTrue(rows.size >= 21)
        assertTrue(rows.all { it.length == rows.size })
        assertTrue(rows.any { row -> row.any { it == '1' } })
        assertNull(qrRows(""))
    }
}

// --- controller behaviour with a fake center API -------------------------

private class FakeCenterAuth : AuthGateway {
    override fun login(email: String, password: String): AuthOutcome =
        AuthOutcome.Authenticated(AuthTokens("access-1", "refresh-1", 3600))

    override fun totp(
        cognitoSession: String,
        username: String,
        code: String,
    ): AuthTokens = AuthTokens("access-1", "refresh-1", 3600)

    override fun refresh(refreshToken: String): AuthTokens =
        AuthTokens("access-2", "refresh-2", 3600)

    override fun securityInfo(accessToken: String): SecurityInfo =
        SecurityInfo(emailVerified = true, mfaEnabled = false)
}

private class FakeCenterPortalApi : PortalApi {
    override fun accountId(accessToken: String): String = "acc-1"
    override fun subscription(
        accessToken: String,
        nowEpochMs: Long,
    ): SubscriptionSnapshot = SubscriptionSnapshot(
        planId = "monthly_basic", planLabel = "基础月付",
        state = PlanState.ACTIVE, totalBytes = 1000, unlimited = false,
        usedBytes = 100, remainingBytes = 900,
        validFromEpochMs = 0, validUntilEpochMs = Long.MAX_VALUE / 2,
        usageUpdatedAtEpochMs = 0, maxDevices = 3,
    )

    override fun nodes(
        accessToken: String,
        nowEpochMs: Long,
        fallbackPlanId: String?,
    ): List<NodeItem> = emptyList()
}

private class FakeCenterApi : AccountCenterApi {
    var confirmKeys = mutableListOf<String>()
    var confirmFailures = ArrayDeque<CenterApiException>()
    var rechargeStatus = "pending"
    var rechargePolls = 0
    var creditedAfterPolls = Int.MAX_VALUE

    private val offer = CatalogOffer(
        offerRef = "plan-100", category = "plan",
        titleZh = "100GB 月付", titleEn = "100GB Monthly",
        summaryZh = "", summaryEn = "", baseCoinUnits = 30,
        durationDays = 30, monthlyTrafficGb = 100, trafficGb = null,
        neverExpires = false, discountBasisPoints = 0,
    )

    override fun catalogOffers(accessToken: String) = listOf(offer)
    override fun catalogOffer(accessToken: String, offerRef: String) = offer
    override fun checkoutQuote(
        accessToken: String,
        offerRef: String,
        idempotencyKey: String,
    ) = CheckoutQuote(
        quoteRef = "q1", offer = offer, amountUnits = 30,
        purchaseAvailability = "available", shortfallUnits = 0,
        expiresAtEpochMs = null, planSwitchKind = "renewal",
        planSwitchEffectiveAtEpochMs = null,
    )

    override fun checkoutConfirm(
        accessToken: String,
        quoteRef: String,
        idempotencyKey: String,
    ): CommerceOrder {
        confirmKeys += idempotencyKey
        confirmFailures.removeFirstOrNull()?.let { throw it }
        return CommerceOrder(
            "c1", "100GB 月付", "100GB Monthly", 30,
            "captured", "delivered", null, 1_000,
        )
    }

    override fun checkoutCancel(
        accessToken: String,
        orderRef: String,
        idempotencyKey: String,
    ): CommerceOrder = CommerceOrder(
        orderRef, "套餐", "Plan", 30, "cancelled", "not_requested",
        null, 1_000,
    )

    override fun commerceOrders(
        accessToken: String,
        afterCreatedAt: String?,
        afterOrderRef: String?,
    ) = CommerceOrderPage(emptyList(), null, null)

    override fun rechargeOffers(accessToken: String) = listOf(
        RechargeOffer("r50", 50, 5000, "CNY", 2, listOf("alipay", "wechat_pay")),
    )

    private fun rechargeOrder(status: String) = RechargeOrder(
        orderRef = "r1", offerRef = "r50", expectedPaidCoinUnits = 50,
        amountMinor = 5000, currency = "CNY", currencyExponent = 2,
        paymentMethod = "alipay", status = status,
        payUrl = "https://agent-control.flinkvpn.com/pay/recharge/r1?t=x",
        payExpiresAtEpochMs = null, expiresAtEpochMs = null,
        createdAtEpochMs = 2_000,
    )

    override fun createRechargeOrder(
        accessToken: String,
        offerRef: String,
        paymentMethod: String?,
        idempotencyKey: String,
    ): RechargeOrder = rechargeOrder(rechargeStatus)

    override fun rechargeOrders(accessToken: String): List<RechargeOrder> =
        if (rechargeStatus == "none") {
            emptyList()
        } else {
            listOf(rechargeOrder(rechargeStatus))
        }

    override fun rechargeOrder(
        accessToken: String,
        orderRef: String,
    ): RechargeOrder {
        rechargePolls++
        if (rechargePolls >= creditedAfterPolls) rechargeStatus = "credited"
        return rechargeOrder(rechargeStatus)
    }

    override fun wallet(accessToken: String) = WalletSummary(
        status = "active", paidCoins = 100, bonusCoins = 0,
        rewardCoins = 0, spendableUnits = 100, heldUnits = 0,
        pendingUnits = null,
    )

    override fun walletLedger(
        accessToken: String,
        afterOccurredAt: String?,
        afterEntryRef: String?,
    ) = WalletLedgerPage(emptyList(), null, null)

    override fun giftPreview(code: String) = GiftPreview(
        "coins", "50 Coins", null, 50, null, null, null,
    )

    override fun giftRedeem(
        accessToken: String,
        code: String,
        idempotencyKey: String,
    ) = GiftRedemption("credited", "coins", "50 Coins", 50, false)

    override fun giftPurchase(
        accessToken: String,
        offerRef: String,
        themeId: String,
        idempotencyKey: String,
    ) = GiftPurchaseResult(
        "p1", "0123456789abcdef0123456789abcdef", 30, null, "issued",
    )

    override fun myGifts(accessToken: String) =
        MyGiftsResult(emptyList(), 0, 0, 0)

    override fun giftReissue(
        accessToken: String,
        purchaseRef: String,
        idempotencyKey: String,
    ) = GiftPurchaseResult(
        purchaseRef, "fedcba9876543210fedcba9876543210", 30, null, "issued",
    )

    override fun giftEmail(
        accessToken: String,
        code: String,
        email: String,
        message: String,
        idempotencyKey: String,
    ) = Unit

    override fun referralProfile(accessToken: String) =
        ReferralProfile(true, null, null, null)

    override fun referralPerformance(accessToken: String) =
        ReferralPerformance(0, 0, 0, 0, 0, false)

    override fun referralLink(accessToken: String, idempotencyKey: String) =
        ReferralProfile(
            true,
            "https://flinkvpn.com/r/0123456789abcdef0123456789abcdef",
            null, null,
        )
}

class AccountCenterControllerTest {
    private fun signedInController(
        centerApi: FakeCenterApi,
        store: MemorySecureSessionStore = MemorySecureSessionStore(),
    ): Pair<AccountController, () -> AccountUiState> {
        var latest = AccountUiState()
        val latch = CountDownLatch(1)
        val controller = AccountController(
            auth = FakeCenterAuth(),
            api = FakeCenterPortalApi(),
            store = store,
            openUrl = {},
            onState = { state ->
                latest = state
                if (state.center.loadedOnce) latch.countDown()
            },
            centerApi = centerApi,
        )
        controller.login("user@example.com", "password", remember = true)
        assertTrue(
            latch.await(10, TimeUnit.SECONDS),
            "center load after sign-in",
        )
        return controller to { latest }
    }

    private fun awaitState(
        state: () -> AccountUiState,
        description: String,
        predicate: (AccountUiState) -> Boolean,
    ): AccountUiState {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val current = state()
            if (predicate(current)) return current
            Thread.sleep(50)
        }
        throw AssertionError("timed out waiting for $description: ${state()}")
    }

    @Test
    fun signInLoadsCenterSections() {
        val (_, state) = signedInController(FakeCenterApi())
        val center = state().center
        assertEquals(1, center.offers.size)
        assertEquals(1, center.rechargeOffers.size)
        assertEquals(100L, center.wallet?.spendableUnits)
        assertEquals(true, center.security.emailVerified)
        assertTrue(center.errors.isEmpty(), "errors: ${center.errors}")
    }

    @Test
    fun ambiguousConfirmFailureReusesPersistedIntentKey() {
        val api = FakeCenterApi()
        val store = MemorySecureSessionStore()
        val (controller, state) = signedInController(api, store)
        controller.quoteOffer("plan-100")
        awaitState(state, "quote") { it.center.quote != null }
        // First confirm: network ambiguity (not definitive).
        api.confirmFailures += CenterApiException(
            code = null, httpStatus = 0,
            message = "network", definitive = false,
        )
        controller.confirmQuote()
        awaitState(state, "confirm error") {
            it.center.actionError != null && it.center.busyAction == null
        }
        assertEquals(1, api.confirmKeys.size)
        assertTrue(
            store.loadCommerceIntents().isNotEmpty(),
            "intent must survive an ambiguous failure",
        )
        // Retry: same key replayed, then intent cleared on success.
        controller.confirmQuote()
        awaitState(state, "confirm success") {
            it.center.actionMessage?.contains("购买成功") == true
        }
        assertEquals(2, api.confirmKeys.size)
        assertEquals(api.confirmKeys[0], api.confirmKeys[1])
        assertTrue(
            store.loadCommerceIntents()
                .none { it.scope.startsWith("checkout-confirm") },
            "intent cleared after definitive success",
        )
    }

    @Test
    fun definitiveQuoteExpiryRequotesAndClearsIntent() {
        val api = FakeCenterApi()
        val store = MemorySecureSessionStore()
        val (controller, state) = signedInController(api, store)
        controller.quoteOffer("plan-100")
        awaitState(state, "quote") { it.center.quote != null }
        api.confirmFailures += CenterApiException(
            code = "quote_expired", httpStatus = 409,
            message = "expired", definitive = true,
        )
        controller.confirmQuote()
        val after = awaitState(state, "requote") {
            it.center.actionError?.contains("重新报价") == true &&
                it.center.quote != null
        }
        assertNotNull(after.center.quote)
        assertTrue(
            store.loadCommerceIntents()
                .none { it.scope.startsWith("checkout-confirm") },
        )
    }

    @Test
    fun rechargePollingCreditsAndStops() {
        val api = FakeCenterApi()
        api.rechargeStatus = "none"
        val (controller, state) = signedInController(api)
        api.rechargeStatus = "pending"
        api.creditedAfterPolls = 1
        controller.createRecharge("r50", "alipay")
        val credited = awaitState(state, "recharge credited") {
            it.center.activeRecharge?.credited == true
        }
        assertTrue(credited.center.rechargeQrRows.isNotEmpty())
        assertTrue(api.rechargePolls >= 1)
    }

    @Test
    fun unfinishedRechargeRecoversOnLoad() {
        val api = FakeCenterApi()
        api.rechargeStatus = "pending"
        val (_, state) = signedInController(api)
        val recovered = awaitState(state, "recovered recharge") {
            it.center.activeRecharge?.orderRef == "r1"
        }
        assertTrue(recovered.center.rechargeQrRows.isNotEmpty())
    }

    @Test
    fun subLinkModeNeverLoadsCenter() {
        val center = AccountUiState(
            phase = AccountPhase.SIGNED_IN,
            source = NodeSource.SUBSCRIPTION_LINK,
        ).center
        assertTrue(center.offers.isEmpty())
        assertNull(center.wallet)
        assertFalse(center.loadedOnce)
    }
}

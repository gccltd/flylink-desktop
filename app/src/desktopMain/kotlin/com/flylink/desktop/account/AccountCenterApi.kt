package com.flylink.desktop.account

import com.flylink.desktop.CatalogOffer
import com.flylink.desktop.CheckoutQuote
import com.flylink.desktop.CommerceOrder
import com.flylink.desktop.CommerceOrderPage
import com.flylink.desktop.GiftPreview
import com.flylink.desktop.GiftPurchaseResult
import com.flylink.desktop.GiftRedemption
import com.flylink.desktop.MyGiftsResult
import com.flylink.desktop.RechargeOffer
import com.flylink.desktop.RechargeOrder
import com.flylink.desktop.ReferralPerformance
import com.flylink.desktop.ReferralProfile
import com.flylink.desktop.WalletLedgerPage
import com.flylink.desktop.WalletSummary
import com.flylink.desktop.parseCatalogOffer
import com.flylink.desktop.parseCatalogOffers
import com.flylink.desktop.parseCheckoutQuote
import com.flylink.desktop.parseCommerceOrder
import com.flylink.desktop.parseCommerceOrders
import com.flylink.desktop.parseErrorCode
import com.flylink.desktop.parseGiftPreview
import com.flylink.desktop.parseGiftPurchase
import com.flylink.desktop.parseGiftRedemption
import com.flylink.desktop.parseMyGifts
import com.flylink.desktop.parseRechargeOffers
import com.flylink.desktop.parseRechargeOrder
import com.flylink.desktop.parseRechargeOrders
import com.flylink.desktop.parseReferralPerformance
import com.flylink.desktop.parseReferralProfile
import com.flylink.desktop.parseWallet
import com.flylink.desktop.parseWalletLedger
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.ipc.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * A write/read failure carrying the server's machine error code
 * (never a response body). [definitive] is true when the server
 * clearly rejected or completed the intention, so the persisted
 * idempotency intent may be cleared; network ambiguity and 5xx
 * keep the intent for a same-key retry.
 */
class CenterApiException(
    val code: String?,
    val httpStatus: Int,
    message: String,
    val definitive: Boolean,
) : Exception(message) {
    override fun toString(): String =
        "CenterApiException(code=$code, status=$httpStatus)"
}

/**
 * Account-center client over the same formal surface as
 * [PortalApi]: Bearer access token only, no cookies, no server
 * secrets. Production paths go through the Portal relay
 * (/api/read|write/v1/…); an isolated Worker mounts /v1/…
 * ([portalApiPath] is the single place that knows this).
 * Gift-card my-gifts is a GET on the write surface, matching
 * Portal's routing. Refund is deliberately not exposed.
 */
interface AccountCenterApi {
    fun catalogOffers(accessToken: String): List<CatalogOffer>
    fun catalogOffer(accessToken: String, offerRef: String): CatalogOffer
    fun checkoutQuote(
        accessToken: String,
        offerRef: String,
        idempotencyKey: String,
    ): CheckoutQuote

    fun checkoutConfirm(
        accessToken: String,
        quoteRef: String,
        idempotencyKey: String,
    ): CommerceOrder

    fun checkoutCancel(
        accessToken: String,
        orderRef: String,
        idempotencyKey: String,
    ): CommerceOrder

    fun commerceOrders(
        accessToken: String,
        afterCreatedAt: String?,
        afterOrderRef: String?,
    ): CommerceOrderPage

    fun rechargeOffers(accessToken: String): List<RechargeOffer>
    fun createRechargeOrder(
        accessToken: String,
        offerRef: String,
        paymentMethod: String?,
        idempotencyKey: String,
    ): RechargeOrder

    fun rechargeOrders(accessToken: String): List<RechargeOrder>
    fun rechargeOrder(accessToken: String, orderRef: String): RechargeOrder
    fun wallet(accessToken: String): WalletSummary
    fun walletLedger(
        accessToken: String,
        afterOccurredAt: String?,
        afterEntryRef: String?,
    ): WalletLedgerPage

    fun giftPreview(code: String): GiftPreview
    fun giftRedeem(
        accessToken: String,
        code: String,
        idempotencyKey: String,
    ): GiftRedemption

    fun giftPurchase(
        accessToken: String,
        offerRef: String,
        themeId: String,
        idempotencyKey: String,
    ): GiftPurchaseResult

    fun myGifts(accessToken: String): MyGiftsResult
    fun giftReissue(
        accessToken: String,
        purchaseRef: String,
        idempotencyKey: String,
    ): GiftPurchaseResult

    fun giftEmail(
        accessToken: String,
        code: String,
        email: String,
        message: String,
        idempotencyKey: String,
    )

    fun referralProfile(accessToken: String): ReferralProfile
    fun referralPerformance(accessToken: String): ReferralPerformance
    fun referralLink(
        accessToken: String,
        idempotencyKey: String,
    ): ReferralProfile
}

class HttpAccountCenterApi(
    private val http: HttpClient = HttpsCognitoAuthGateway.defaultHttpClient(),
    private val config: DesktopBackendConfig =
        DesktopBackendConfig.production(),
) : AccountCenterApi {
    private val apiOrigin: String get() = config.apiOrigin
    private val isolatedOrigin: String?
        get() = if (config.isolated) config.apiOrigin else null

    private fun readPath(suffix: String): String =
        portalApiPath(config.isolated, write = false, suffix)

    private fun writePath(suffix: String): String =
        portalApiPath(config.isolated, write = true, suffix)

    override fun catalogOffers(accessToken: String): List<CatalogOffer> =
        parseCatalogOffers(get(readPath("/catalog/offers"), accessToken))
            ?: throw protocol()

    override fun catalogOffer(
        accessToken: String,
        offerRef: String,
    ): CatalogOffer =
        parseCatalogOffer(
            get(readPath("/catalog/offers/${segment(offerRef)}"), accessToken),
        ) ?: throw protocol()

    override fun checkoutQuote(
        accessToken: String,
        offerRef: String,
        idempotencyKey: String,
    ): CheckoutQuote = parseCheckoutQuote(
        post(
            writePath("/me/checkout/quote"), accessToken,
            mapOf("offerRef" to offerRef), idempotencyKey,
        ),
    ) ?: throw protocol()

    override fun checkoutConfirm(
        accessToken: String,
        quoteRef: String,
        idempotencyKey: String,
    ): CommerceOrder = parseCommerceOrder(
        post(
            writePath("/me/checkout/confirm"), accessToken,
            mapOf("quoteRef" to quoteRef), idempotencyKey,
        ),
    ) ?: throw protocol()

    override fun checkoutCancel(
        accessToken: String,
        orderRef: String,
        idempotencyKey: String,
    ): CommerceOrder = parseCommerceOrder(
        post(
            writePath("/me/checkout/cancel"), accessToken,
            mapOf("orderRef" to orderRef), idempotencyKey,
        ),
    ) ?: throw protocol()

    override fun commerceOrders(
        accessToken: String,
        afterCreatedAt: String?,
        afterOrderRef: String?,
    ): CommerceOrderPage {
        val query = StringBuilder("?limit=20")
        if (afterCreatedAt != null && afterOrderRef != null) {
            query.append("&afterCreatedAt=").append(queryValue(afterCreatedAt))
            query.append("&afterOrderRef=").append(queryValue(afterOrderRef))
        }
        return parseCommerceOrders(
            get(readPath("/me/commerce/orders") + query, accessToken),
        ) ?: throw protocol()
    }

    override fun rechargeOffers(accessToken: String): List<RechargeOffer> =
        parseRechargeOffers(get(readPath("/recharge/offers"), accessToken))
            ?: throw protocol()

    override fun createRechargeOrder(
        accessToken: String,
        offerRef: String,
        paymentMethod: String?,
        idempotencyKey: String,
    ): RechargeOrder {
        val body = mutableMapOf<String, Any?>("offerRef" to offerRef)
        if (paymentMethod != null) body["paymentMethod"] = paymentMethod
        return parseRechargeOrder(
            post(writePath("/me/recharge/orders"), accessToken, body, idempotencyKey),
            isolatedOrigin,
        ) ?: throw protocol()
    }

    override fun rechargeOrders(accessToken: String): List<RechargeOrder> =
        parseRechargeOrders(
            get(readPath("/me/recharge/orders"), accessToken), isolatedOrigin,
        ) ?: throw protocol()

    override fun rechargeOrder(
        accessToken: String,
        orderRef: String,
    ): RechargeOrder = parseRechargeOrder(
        get(readPath("/me/recharge/orders/${segment(orderRef)}"), accessToken),
        isolatedOrigin,
    ) ?: throw protocol()

    override fun wallet(accessToken: String): WalletSummary =
        parseWallet(get(readPath("/me/wallet"), accessToken))
            ?: throw protocol()

    override fun walletLedger(
        accessToken: String,
        afterOccurredAt: String?,
        afterEntryRef: String?,
    ): WalletLedgerPage {
        val query = StringBuilder("?limit=20")
        if (afterOccurredAt != null && afterEntryRef != null) {
            query.append("&afterOccurredAt=").append(queryValue(afterOccurredAt))
            query.append("&afterEntryRef=").append(queryValue(afterEntryRef))
        }
        return parseWalletLedger(
            get(readPath("/me/wallet/ledger") + query, accessToken),
        ) ?: throw protocol()
    }

    override fun giftPreview(code: String): GiftPreview =
        parseGiftPreview(
            postUnauthenticated(
                writePath("/giftcard/preview"), mapOf("code" to code),
            ),
        ) ?: throw protocol()

    override fun giftRedeem(
        accessToken: String,
        code: String,
        idempotencyKey: String,
    ): GiftRedemption = parseGiftRedemption(
        post(
            writePath("/me/giftcard/redeem"), accessToken,
            // Channel vocabulary is the Worker's; desktop sends the
            // same value Portal's native surface uses.
            mapOf("code" to code, "channel" to "web"), idempotencyKey,
        ),
    ) ?: throw protocol()

    override fun giftPurchase(
        accessToken: String,
        offerRef: String,
        themeId: String,
        idempotencyKey: String,
    ): GiftPurchaseResult = parseGiftPurchase(
        post(
            writePath("/me/giftcard/purchase"), accessToken,
            mapOf("offerRef" to offerRef, "themeId" to themeId),
            idempotencyKey,
        ),
    ) ?: throw protocol()

    override fun myGifts(accessToken: String): MyGiftsResult =
        parseMyGifts(get(writePath("/me/giftcard/my-gifts"), accessToken))
            ?: throw protocol()

    override fun giftReissue(
        accessToken: String,
        purchaseRef: String,
        idempotencyKey: String,
    ): GiftPurchaseResult = parseGiftPurchase(
        post(
            writePath("/me/giftcard/my-gifts/${segment(purchaseRef)}/reissue"),
            accessToken, emptyMap(), idempotencyKey,
        ),
    ) ?: throw protocol()

    override fun giftEmail(
        accessToken: String,
        code: String,
        email: String,
        message: String,
        idempotencyKey: String,
    ) {
        post(
            writePath("/me/giftcard/gift-email"), accessToken,
            mapOf("code" to code, "email" to email, "message" to message),
            idempotencyKey,
        )
    }

    override fun referralProfile(accessToken: String): ReferralProfile =
        parseReferralProfile(
            get(readPath("/me/referral/profile"), accessToken),
        ) ?: throw protocol()

    override fun referralPerformance(
        accessToken: String,
    ): ReferralPerformance = parseReferralPerformance(
        get(readPath("/me/referral/performance"), accessToken),
    ) ?: throw protocol()

    override fun referralLink(
        accessToken: String,
        idempotencyKey: String,
    ): ReferralProfile = parseReferralProfile(
        post(
            writePath("/me/referral/link"), accessToken,
            emptyMap(), idempotencyKey,
        ),
    ) ?: throw protocol()

    // --- transport ------------------------------------------------------

    private fun get(path: String, accessToken: String): String {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(apiOrigin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Authorization", "Bearer $accessToken")
            .GET()
            .build()
        return checked(send(request))
    }

    private fun post(
        path: String,
        accessToken: String,
        body: Map<String, Any?>,
        idempotencyKey: String,
    ): String {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(apiOrigin + path))
            .timeout(Duration.ofSeconds(30))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $accessToken")
            .header("Idempotency-Key", idempotencyKey)
            .POST(HttpRequest.BodyPublishers.ofString(Json.encode(body)))
            .build()
        return checked(send(request))
    }

    /** Face-value preview is unauthenticated by contract. */
    private fun postUnauthenticated(
        path: String,
        body: Map<String, Any?>,
    ): String {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(apiOrigin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.encode(body)))
            .build()
        return checked(send(request))
    }

    private fun send(request: HttpRequest): HttpResponse<String> {
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: Exception) {
            // Ambiguous: the write may have landed. Not definitive,
            // so the caller's idempotency intent survives for retry.
            throw CenterApiException(
                code = null, httpStatus = 0,
                message = "网络连接失败，请检查网络后重试。结果未确认时不要换新操作重复提交，点重试即可。",
                definitive = false,
            )
        }
        if (response.body().length > MAX_API_BYTES) throw protocol()
        return response
    }

    private fun checked(response: HttpResponse<String>): String {
        val status = response.statusCode()
        if (status in 200..299) return response.body()
        val code = parseErrorCode(response.body())
        throw when {
            status == 401 -> AccountException.sessionExpired()
            status == 429 -> CenterApiException(
                code, status, "操作太频繁，请稍后再试。", definitive = false,
            )
            status >= 500 -> CenterApiException(
                code, status,
                "服务暂时不可用，请稍后点重试（会沿用同一次操作，不会重复扣费）。",
                definitive = false,
            )
            else -> CenterApiException(
                code, status,
                centerErrorMessage(code),
                definitive = true,
            )
        }
    }

    private fun protocol(): CenterApiException = CenterApiException(
        code = null, httpStatus = 0,
        message = "服务器返回了无法识别的数据，请稍后重试。",
        definitive = false,
    )

    private fun segment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

    private fun queryValue(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8)

    private companion object {
        const val MAX_API_BYTES = 524_288
    }
}

/** Plain-language message for a server error code (code only, no body). */
fun centerErrorMessage(code: String?): String = when (code) {
    "quote_expired" -> "报价已过期，已为你重新报价，请确认新价格后再购买。"
    "quote_stale" -> "套餐价格或状态已变化，已重新报价，请确认后再购买。"
    "insufficient_coins", "insufficient_paid_coins" ->
        "Coins 余额不足，请先充值后再购买。"
    "offer_unavailable" -> "该套餐暂时不可购买，请刷新后重试。"
    "cancel_window_closed" -> "已超过可取消时间，订单不能再取消。"
    "capture_in_progress" -> "订单正在处理中，请稍后刷新订单查看结果。"
    "reconciliation_required", "checkout_reconciliation_required" ->
        "订单结果需要人工核对，请勿重复购买，稍后刷新或联系客服。"
    "giftcard_code_invalid" -> "礼品卡卡密不正确或已失效，请核对后重试。"
    "giftcard_idempotency_conflict" ->
        "上一次操作参数不一致，已停止以免重复扣费，请刷新后重试。"
    "email_not_configured" -> "邮件赠送暂未开通，可复制领取链接发给朋友。"
    "email_send_failed" -> "邮件发送失败，请稍后重试或复制领取链接发送。"
    "invalid_email" -> "邮箱地址不正确，请核对后重试。"
    "gift_not_found" -> "未找到这张礼品卡，请刷新我的礼品后重试。"
    "referral_account_ineligible" -> "当前账号暂不符合邀请资格。"
    "referral_policy_unavailable" -> "邀请奖励规则暂未开放，请稍后再试。"
    "wallet_not_active", "wallet_unavailable" ->
        "钱包尚未启用，首次充值到账后会自动启用。"
    "commerce_unavailable", "business_write_unavailable",
    "business_write_not_enabled", "checkout_isolation_required" ->
        "该功能暂未开放，请稍后再试。"
    "idempotency_key_required", "invalid_idempotency_key" ->
        "操作校验失败，请重试。"
    "idempotency_key_reused" ->
        "上一次操作已提交，请刷新查看结果，不要重复提交。"
    else -> "操作失败，请稍后重试。"
}

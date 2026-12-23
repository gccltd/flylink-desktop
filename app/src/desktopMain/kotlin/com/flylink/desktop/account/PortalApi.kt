package com.flylink.desktop.account

import com.flylink.desktop.sendWithDirectFallback

import com.flylink.shared.core.account.SubscriptionNodes
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.parseMeAccountId
import com.flylink.shared.core.account.parseSubscription
import com.flylink.shared.core.account.parseSubscriptionDelivery
import com.flylink.shared.core.account.parseSubscriptionNodesWithEndpoints
import com.flylink.shared.core.ipc.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/**
 * Formal read/write surface client. All calls carry the access
 * token as a Bearer credential and nothing else (no cookies, no
 * ingress key - the same boundary as Portal's BFF calls and
 * Android's formal transport). Production token is Cognito's;
 * isolated mode carries the iso-login token to the isolated
 * origin instead. A 401 surfaces as SESSION_EXPIRED so the
 * controller can refresh once (production) or land on
 * "login expired" (isolated, where no refresh token exists).
 *
 * Path shapes differ by backend: production goes through the
 * Portal relay (`/api/read/v1/...`, `/api/write/v1/...`), while
 * an isolated origin IS the Worker, which mounts the same
 * handlers at `/v1/...` (verified live against the local
 * isolated instance 2026-12-20: `/api/read/v1/me` 404s there,
 * `/v1/me` answers). [portalApiPath] is the single place that
 * knows this.
 */
internal fun portalApiPath(
    isolated: Boolean,
    write: Boolean,
    suffix: String,
): String = when {
    isolated -> "/v1$suffix"
    write -> "/api/write/v1$suffix"
    else -> "/api/read/v1$suffix"
}
interface PortalApi {
    /** GET /api/read/v1/me -> bound account id (active accounts only). */
    fun accountId(accessToken: String): String

    /** Entitlements + usage rollup, joined like Portal's account page. */
    fun subscription(accessToken: String, nowEpochMs: Long): SubscriptionSnapshot

    /**
     * Real node list from the account subscription artifact, with
     * memory-only probe endpoints for the latency test.
     * [fallbackPlanId] is the entitlement plan, used for the generate
     * mint only when the requests list carries no plan hint.
     * Returns empty when the server has no delivery for this account.
     */
    fun nodes(
        accessToken: String,
        nowEpochMs: Long,
        fallbackPlanId: String?,
    ): SubscriptionNodes
}

class HttpPortalApi(
    private val http: HttpClient = HttpsCognitoAuthGateway.defaultHttpClient(),
    private val config: DesktopBackendConfig =
        DesktopBackendConfig.production(),
) : PortalApi {
    private val apiOrigin: String get() = config.apiOrigin

    private fun readPath(suffix: String): String =
        portalApiPath(config.isolated, write = false, suffix)

    private fun writePath(suffix: String): String =
        portalApiPath(config.isolated, write = true, suffix)

    override fun accountId(accessToken: String): String {
        val body = get(readPath("/me"), accessToken)
        return parseMeAccountId(body) ?: throw AccountException.sessionExpired()
    }

    override fun subscription(accessToken: String, nowEpochMs: Long): SubscriptionSnapshot {
        val entitlements = get(readPath("/me/entitlements"), accessToken)
        // Usage is a rollup; if it fails the plan still renders with
        // honest "暂无数据" usage instead of failing the whole sync.
        val usage = runCatching { get(readPath("/me/usage"), accessToken) }
            .getOrElse { e ->
                if (e is AccountException &&
                    e.kind == AccountErrorKind.SESSION_EXPIRED
                ) {
                    throw e
                }
                null
            }
        return parseSubscription(entitlements, usage, nowEpochMs)
    }

    override fun nodes(
        accessToken: String,
        nowEpochMs: Long,
        fallbackPlanId: String?,
    ): SubscriptionNodes {
        val requests = get(readPath("/me/subscription/requests"), accessToken)
        val delivery = parseSubscriptionDelivery(requests, nowEpochMs)
        var url = delivery.subscriptionUrl
        if (url == null) {
            val planId = delivery.generatePlanId ?: fallbackPlanId
                ?: return SubscriptionNodes(emptyList(), emptyMap())
            url = generateSubscriptionUrl(accessToken, planId)
                ?: return SubscriptionNodes(emptyList(), emptyMap())
        }
        val artifact = downloadArtifact(url)
        return parseSubscriptionNodesWithEndpoints(artifact)
    }

    /**
     * POST /api/write/v1/me/subscription/generate — the same mint
     * Android performs when no stored URL exists yet. The server stores
     * the delivery, so repeat syncs read it back from requests instead
     * of minting again. Idempotency-Key guards a retried mint.
     */
    private fun generateSubscriptionUrl(accessToken: String, planId: String): String? {
        val body = post(
            writePath("/me/subscription/generate"),
            accessToken,
            Json.encode(mapOf("planId" to planId, "clientTarget" to "clash")),
            idempotencyKey = "desktop-${UUID.randomUUID()}",
        )
        val root = runCatching { Json.parse(body) }.getOrNull() as? Map<*, *>
            ?: return null
        val request = root["request"] as? Map<*, *> ?: return null
        return (request["subscriptionUrl"] as? String)?.takeIf { it.isNotBlank() }
    }

    /**
     * Download the artifact from an allowlisted subscription origin
     * only, without any Authorization header (the URL is the
     * capability; it is never logged or persisted by this client).
     */
    private fun downloadArtifact(url: String): String {
        val uri = runCatching { URI.create(url) }.getOrNull()
            ?: throw AccountException.protocol()
        val host = uri.host?.lowercase()
            ?: throw AccountException.protocol()
        val hostPart = if (':' in host) "[$host]" else host
        val origin = "${uri.scheme?.lowercase()}://$hostPart" +
            if (uri.port > 0) ":${uri.port}" else ""
        // Allowlist comes from the backend config: production keeps
        // the two sub.* origins; isolated mode allows ONLY the
        // isolated origins (http loopback included), never production.
        if (uri.userInfo != null || origin !in config.subscriptionOrigins) {
            throw AccountException(
                AccountErrorKind.PROTOCOL,
                "订阅地址不在允许范围内，已拒绝下载。",
            )
        }
        val request = HttpRequest.newBuilder()
            .uri(uri)
            .timeout(Duration.ofSeconds(30))
            .header("Accept", "text/yaml, text/plain")
            .header("Cache-Control", "no-store")
            .GET()
            .build()
        val response = send(request, MAX_ARTIFACT_BYTES)
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw AccountException(
                AccountErrorKind.UNAVAILABLE,
                "订阅链接已失效，请手动同步重试或到用户中心处理。",
            )
        }
        if (response.statusCode() !in 200..299) throw AccountException.unavailable()
        return response.body()
    }

    private fun get(path: String, accessToken: String): String {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(apiOrigin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Authorization", "Bearer $accessToken")
            .GET()
            .build()
        return checked(send(request, MAX_API_BYTES))
    }

    private fun post(
        path: String,
        accessToken: String,
        jsonBody: String,
        idempotencyKey: String,
    ): String {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(apiOrigin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $accessToken")
            .header("Idempotency-Key", idempotencyKey)
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
            .build()
        return checked(send(request, MAX_API_BYTES))
    }

    private fun checked(response: HttpResponse<String>): String = when {
        response.statusCode() == 401 -> throw AccountException.sessionExpired()
        response.statusCode() == 429 -> throw AccountException(
            AccountErrorKind.RATE_LIMITED, "操作太频繁，请稍后再试。",
        )
        response.statusCode() in 200..299 -> response.body()
        response.statusCode() >= 500 -> throw AccountException.unavailable()
        else -> throw AccountException.protocol()
    }

    private fun send(
        request: HttpRequest,
        maxBytes: Int,
    ): HttpResponse<String> {
        val response = try {
            http.sendWithDirectFallback(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: Exception) {
            throw AccountException.network()
        }
        if (response.body().length > maxBytes) throw AccountException.protocol()
        return response
    }

    private companion object {
        const val MAX_API_BYTES = 262_144
        const val MAX_ARTIFACT_BYTES = 2_097_152
    }
}

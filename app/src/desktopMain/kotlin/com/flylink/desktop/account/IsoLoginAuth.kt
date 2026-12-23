package com.flylink.desktop.account

import com.flylink.desktop.sendWithDirectFallback

import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.ipc.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Isolated-only test login (Yi 2026-12-20): in isolated mode the
 * client signs in against the isolated backend's
 * `POST /api/desktop/iso-login` with the isolated test username +
 * password. It never touches production Cognito (no SRP, no
 * bootstrap, no TOTP), and the password goes only to the isolated
 * origin the operator explicitly configured.
 *
 * Backend contract (proxy-gateway-minimal #1157, isolated mode
 * only): wrong username/password are an indistinguishable
 * 401 `invalid_credentials`; success returns
 * `{access_token, token_type:"Bearer", expires_at_ms, account_id,
 * username}` with a 1-hour token and NO refresh token. The same
 * Bearer token then authorizes entitlements/nodes (PortalApi) and
 * device registration + Grant issuance (GrantBackend), which
 * already point at the isolated origin. When it expires there is
 * nothing to refresh: the controller lands on "登录已过期" and the
 * operator signs in again.
 *
 * Fail-closed: constructed with a non-isolated config this gateway
 * refuses to send anything (a wiring mistake must never post a
 * password to the production origin's iso-login path).
 */
class IsoLoginAuthGateway(
    private val config: DesktopBackendConfig,
    private val http: HttpClient = HttpsCognitoAuthGateway.defaultHttpClient(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) : AuthGateway {

    override fun login(email: String, password: String): AuthOutcome {
        // `email` is the isolated test username here (the login
        // form labels it 用户名 in isolated mode).
        val username = email.trim()
        if (!config.usesIsoLogin) {
            throw AccountException(
                AccountErrorKind.UNAVAILABLE,
                "隔离登录只能在隔离模式使用，已阻止发送登录请求。",
            )
        }
        val request = HttpRequest.newBuilder()
            .uri(URI.create(config.isoLoginUrl))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    Json.encode(
                        mapOf(
                            "username" to username,
                            "password" to password,
                        ),
                    ),
                ),
            )
            .build()
        val response = try {
            http.sendWithDirectFallback(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: Exception) {
            throw AccountException.network()
        }
        if (response.body().length > MAX_BODY_BYTES) {
            throw AccountException.protocol()
        }
        return when (response.statusCode()) {
            in 200..299 -> AuthOutcome.Authenticated(
                tokens(response.body(), username),
            )
            // Wrong username and wrong password are deliberately
            // indistinguishable on the backend; keep them so here.
            401 -> throw AccountException(
                AccountErrorKind.LOGIN_FAILED,
                "隔离用户名或密码不正确，请核对后重试。",
            )
            429 -> throw AccountException(
                AccountErrorKind.RATE_LIMITED, "操作太频繁，请稍后再试。",
            )
            // 503 = backend not in isolated mode / iso-login not
            // configured there. Say so plainly instead of blaming
            // the credentials.
            503 -> throw AccountException(
                AccountErrorKind.UNAVAILABLE,
                "隔离后端未开启隔离登录（iso-login 不可用），" +
                    "请检查隔离后端配置后重试。",
            )
            in 500..599 -> throw AccountException.unavailable()
            else -> throw AccountException.protocol()
        }
    }

    /** Iso-login has no second factor; never called in practice. */
    override fun totp(
        cognitoSession: String,
        username: String,
        code: String,
    ): AuthTokens = throw AccountException.protocol()

    /**
     * No refresh token exists for an iso session: expiry means
     * signing in again. SESSION_EXPIRED (not NETWORK) so the
     * controller clears any stored state and says 登录已过期
     * instead of offering a restore that can never succeed.
     */
    override fun refresh(refreshToken: String): AuthTokens =
        throw AccountException.sessionExpired()

    private fun tokens(body: String, username: String): AuthTokens {
        val root = runCatching { Json.parse(body) }.getOrNull()
            as? Map<*, *> ?: throw AccountException.protocol()
        val access = (root["access_token"] as? String)
            ?.takeIf { it.isNotBlank() }
            ?: throw AccountException.protocol()
        val tokenType = root["token_type"] as? String
        if (tokenType != null && !tokenType.equals("Bearer", true)) {
            throw AccountException.protocol()
        }
        // The backend echoes the account it authenticated; a
        // mismatch means this response is not for the login we sent.
        val echoedUser = root["username"] as? String
        if (echoedUser != null && echoedUser != username) {
            throw AccountException.protocol()
        }
        val expiresAtMs = (root["expires_at_ms"] as? Number)?.toLong()
            ?: throw AccountException.protocol()
        val remainingMs = expiresAtMs - nowMs()
        // Backend TTL is 1h (hard cap 2h). An already-expired or
        // implausibly long-lived token is not a session we accept.
        if (remainingMs <= 0 || remainingMs > MAX_TTL_MS) {
            throw AccountException.protocol()
        }
        return AuthTokens(
            accessToken = access,
            refreshToken = null,
            expiresInSeconds = remainingMs / 1000,
        )
    }

    private companion object {
        const val MAX_BODY_BYTES = 65_536

        /** 2h backend cap + 5min clock-skew allowance. */
        const val MAX_TTL_MS = (2 * 60 * 60 + 5 * 60) * 1000L
    }
}

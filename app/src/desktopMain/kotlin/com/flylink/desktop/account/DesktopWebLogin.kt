package com.flylink.desktop.account

import com.flylink.desktop.sendWithDirectFallback

import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.ipc.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64

/**
 * Desktop web-login hand-off ("通过 FlinkVPN 登录", contract
 * 2026-12-22): the browser signs in at the Portal, the user
 * explicitly confirms there, and the Portal redirects a one-time
 * code to a loopback listener on this machine. The desktop then
 * redeems code + PKCE verifier for the backend's own revocable
 * desktop session (`fldt_` access 15min / `fldtr_` refresh 30d,
 * rotating). No Cognito token of any kind crosses to the desktop
 * on this path, and nothing here is logged: code, state, verifier
 * and tokens exist only in memory for the exchange.
 *
 * The backend side is flag-gated off by default
 * (DESKTOP_WEB_LOGIN_ENABLED); until Yi enables it, redeem answers
 * 503 and this client says so plainly instead of pretending.
 * Isolated mode never uses this flow (the controller blocks it and
 * the gateway below refuses to send), so an isolated client can
 * never be pointed at the production Portal by this path.
 */

/** Redeemed web-login session: tokens plus the account they bind. */
class WebLoginSession(
    val tokens: AuthTokens,
    val accountId: String,
    val email: String,
) {
    override fun toString(): String = "WebLoginSession([REDACTED])"
}

interface DesktopWebLoginGateway {
    /** POST /api/write/v1/desktop-login/redeem {code, codeVerifier, state}. */
    fun redeem(code: String, codeVerifier: String, state: String): WebLoginSession

    /** POST /api/write/v1/desktop-login/refresh {refreshToken} -> rotated pair. */
    fun refresh(refreshToken: String): AuthTokens

    /** POST /api/write/v1/desktop-login/revoke {refreshToken}. Best-effort. */
    fun revoke(refreshToken: String)
}

/** One web-login attempt; [cancel] unblocks a waiting loopback. */
interface WebLoginRunner {
    /**
     * Open the Portal confirm page via [openUrl] and block until
     * the loopback callback arrives (or timeout / cancel), then
     * redeem and return the session. Throws [AccountException]
     * with a plain-language message on every failure path.
     */
    fun run(portalWebOrigin: String, openUrl: (String) -> Unit): WebLoginSession

    fun cancel()
}

/** PKCE (S256) + state material for one attempt. Memory only. */
internal class WebLoginChallenge(
    val state: String,
    val codeVerifier: String,
    val codeChallenge: String,
) {
    override fun toString(): String = "WebLoginChallenge([REDACTED])"
}

internal object DesktopWebLoginPkce {
    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun generate(random: SecureRandom = SecureRandom()): WebLoginChallenge {
        // 32 random bytes each: state and verifier are both
        // 43-char base64url; the verifier sits inside the PKCE
        // 43..128 length window.
        val state = b64url(ByteArray(32).also(random::nextBytes))
        val verifier = b64url(ByteArray(32).also(random::nextBytes))
        val challenge = b64url(
            MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(StandardCharsets.US_ASCII)),
        )
        return WebLoginChallenge(state, verifier, challenge)
    }

    /**
     * Portal confirm URL. State/challenge travel in the hash
     * fragment (never sent to a server, cleared from the address
     * bar by the Portal on load); the port is this attempt's
     * loopback port.
     */
    fun portalUrl(
        portalWebOrigin: String,
        challenge: WebLoginChallenge,
        port: Int,
    ): String = portalWebOrigin.trimEnd('/') +
        "/#portal=desktop-login" +
        "&state=${challenge.state}" +
        "&challenge=${challenge.codeChallenge}" +
        "&port=$port"
}

/**
 * Single-use loopback callback listener: binds 127.0.0.1 on an
 * ephemeral port, serves only `GET /callback?code=..&state=..`,
 * verifies state in constant time, answers one static success
 * page (no script, no external reference), then closes. Wrong
 * state or a missing code fails the attempt immediately; other
 * paths get a plain 404 and the wait continues (a browser favicon
 * probe must not kill a real login), bounded by [maxStrayRequests]
 * and the overall timeout.
 */
internal class LoopbackCallbackServer(
    private val expectedState: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxStrayRequests: Int = 8,
) {
    private val server: ServerSocket = ServerSocket(
        0, 1, InetAddress.getByName("127.0.0.1"),
    )

    val port: Int get() = server.localPort

    @Volatile
    private var closed = false

    fun close() {
        closed = true
        runCatching { server.close() }
    }

    /** Block for the callback code; closes the listener either way. */
    fun awaitCode(): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var stray = 0
        try {
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) throw timeoutFailure()
                server.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    throw timeoutFailure()
                } catch (e: Exception) {
                    if (closed) throw cancelledFailure()
                    throw AccountException(
                        AccountErrorKind.UNAVAILABLE,
                        "本机登录回调监听失败，请重试。",
                    )
                }
                socket.use { client ->
                    client.soTimeout = CLIENT_TIMEOUT_MS
                    val requestLine = readRequestLine(client)
                    val target = parseRequestTarget(requestLine)
                    if (target == null || target.first != "/callback") {
                        stray++
                        respond(client, 404, FAILURE_PAGE)
                        if (stray > maxStrayRequests) {
                            throw AccountException(
                                AccountErrorKind.LOGIN_FAILED,
                                "网页登录回调异常，请重新点“通过 FlinkVPN 登录”。",
                            )
                        }
                        return@use
                    }
                    val params = target.second
                    val state = params["state"]
                    val code = params["code"]
                    val stateOk = state != null && MessageDigest.isEqual(
                        state.toByteArray(StandardCharsets.UTF_8),
                        expectedState.toByteArray(StandardCharsets.UTF_8),
                    )
                    if (!stateOk || code.isNullOrBlank() || code.length > MAX_CODE_LENGTH) {
                        respond(client, 400, FAILURE_PAGE)
                        throw AccountException(
                            AccountErrorKind.LOGIN_FAILED,
                            "网页登录回调校验失败，请重新点“通过 FlinkVPN 登录”。",
                        )
                    }
                    respond(client, 200, SUCCESS_PAGE)
                    return code
                }
            }
        } finally {
            close()
        }
    }

    private fun readRequestLine(client: Socket): String? = try {
        val reader = BufferedReader(
            InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII),
        )
        // Request line only, length-capped; headers/body are never
        // read (the callback carries everything in the query).
        val line = reader.readLine() ?: return null
        if (line.length > MAX_REQUEST_LINE) null else line
    } catch (_: Exception) {
        null
    }

    /** "GET /callback?code=..&state=.. HTTP/1.1" -> path to params. */
    private fun parseRequestTarget(line: String?): Pair<String, Map<String, String>>? {
        if (line == null) return null
        val parts = line.split(' ')
        if (parts.size < 2 || parts[0] != "GET") return null
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")
        val params = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            val decoded = try {
                URLDecoder.decode(value, StandardCharsets.UTF_8)
            } catch (_: Exception) {
                return null
            }
            params[key] = decoded
        }
        return path to params
    }

    private fun respond(client: Socket, status: Int, page: String) {
        val body = page.toByteArray(StandardCharsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            else -> "Not Found"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Content-Security-Policy: default-src 'none'\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            val out = client.getOutputStream()
            out.write(head.toByteArray(StandardCharsets.US_ASCII))
            out.write(body)
            out.flush()
        }
    }

    private fun timeoutFailure() = AccountException(
        AccountErrorKind.LOGIN_FAILED,
        "网页登录等待超时（5 分钟），请重新点“通过 FlinkVPN 登录”。",
    )

    private fun cancelledFailure() = AccountException(
        AccountErrorKind.LOGIN_FAILED,
        "已取消网页登录。",
    )

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5 * 60 * 1000L
        private const val CLIENT_TIMEOUT_MS = 5_000
        private const val MAX_REQUEST_LINE = 8_192
        private const val MAX_CODE_LENGTH = 512

        // Static pages: no script, no external reference, and the
        // callback parameters are never echoed back.
        private const val SUCCESS_PAGE =
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
                "<title>FlinkVPN</title></head><body>" +
                "<h1>登录成功</h1><p>请回到 FlinkVPN 桌面客户端继续，" +
                "这个页面可以关掉了。</p></body></html>"
        private const val FAILURE_PAGE =
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
                "<title>FlinkVPN</title></head><body>" +
                "<h1>登录未完成</h1><p>请回到 FlinkVPN 桌面客户端，" +
                "重新点“通过 FlinkVPN 登录”。</p></body></html>"
    }
}

/** Default runner: PKCE + loopback + browser + redeem. */
class DesktopWebLoginFlow(
    private val gateway: DesktopWebLoginGateway,
    private val timeoutMs: Long = LoopbackCallbackServer.DEFAULT_TIMEOUT_MS,
    private val random: SecureRandom = SecureRandom(),
) : WebLoginRunner {
    @Volatile
    private var server: LoopbackCallbackServer? = null

    override fun run(
        portalWebOrigin: String,
        openUrl: (String) -> Unit,
    ): WebLoginSession {
        val challenge = DesktopWebLoginPkce.generate(random)
        val loopback = LoopbackCallbackServer(challenge.state, timeoutMs)
        server = loopback
        try {
            val url = DesktopWebLoginPkce.portalUrl(
                portalWebOrigin, challenge, loopback.port,
            )
            try {
                openUrl(url)
            } catch (_: Exception) {
                throw AccountException(
                    AccountErrorKind.UNAVAILABLE,
                    "无法打开浏览器，请检查默认浏览器后重试。",
                )
            }
            val code = loopback.awaitCode()
            return gateway.redeem(code, challenge.codeVerifier, challenge.state)
        } finally {
            loopback.close()
            if (server === loopback) server = null
        }
    }

    override fun cancel() {
        server?.close()
    }
}

/**
 * HTTP gateway for redeem/refresh/revoke. These calls carry no
 * Authorization header and no cookie: the one-time code / refresh
 * token in the body is the credential. Fail-closed in isolated
 * mode, like iso-login in reverse: a wiring mistake must never
 * post a desktop-login credential to an isolated origin, and the
 * controller blocks the flow there anyway.
 */
class HttpDesktopWebLoginGateway(
    private val config: DesktopBackendConfig =
        DesktopBackendConfig.production(),
    private val http: HttpClient = HttpsCognitoAuthGateway.defaultHttpClient(),
) : DesktopWebLoginGateway {

    override fun redeem(
        code: String,
        codeVerifier: String,
        state: String,
    ): WebLoginSession {
        val root = post(
            "/desktop-login/redeem",
            mapOf(
                "code" to code,
                "codeVerifier" to codeVerifier,
                "state" to state,
            ),
            invalidKind = AccountErrorKind.LOGIN_FAILED,
            invalidMessage = "网页登录已失效，请重新点“通过 FlinkVPN 登录”。",
        )
        val accountId = (root["accountId"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw AccountException.protocol()
        val email = (root["email"] as? String)?.takeIf { '@' in it }
            ?: throw AccountException.protocol()
        return WebLoginSession(parseTokens(root), accountId, email)
    }

    override fun refresh(refreshToken: String): AuthTokens {
        val root = post(
            "/desktop-login/refresh",
            mapOf("refreshToken" to refreshToken),
            invalidKind = AccountErrorKind.SESSION_EXPIRED,
            invalidMessage = "登录已过期，请重新登录。",
        )
        return parseTokens(root)
    }

    override fun revoke(refreshToken: String) {
        post(
            "/desktop-login/revoke",
            mapOf("refreshToken" to refreshToken),
            invalidKind = AccountErrorKind.SESSION_EXPIRED,
            invalidMessage = "登录已过期，请重新登录。",
        )
    }

    private fun parseTokens(root: Map<*, *>): AuthTokens {
        val access = root["accessToken"] as? String
        val refresh = root["refreshToken"] as? String
        val expires = (root["expiresInSeconds"] as? Number)?.toLong() ?: 0
        // Contract shapes: fldt_<43 b64url> / fldtr_<43 b64url>,
        // access 15min. Anything else is not a desktop session
        // this client will store or present.
        if (access == null || !ACCESS_PATTERN.matches(access) ||
            refresh == null || !REFRESH_PATTERN.matches(refresh) ||
            expires <= 0 || expires > MAX_ACCESS_TTL_SECONDS
        ) {
            throw AccountException.protocol()
        }
        return AuthTokens(access, refresh, expires)
    }

    private fun post(
        suffix: String,
        body: Map<String, Any?>,
        invalidKind: AccountErrorKind,
        invalidMessage: String,
    ): Map<*, *> {
        if (config.isolated) {
            throw AccountException(
                AccountErrorKind.UNAVAILABLE,
                "隔离模式不启用网页登录，已阻止发送请求。",
            )
        }
        val path = portalApiPath(isolated = false, write = true, suffix)
        val request = HttpRequest.newBuilder()
            .uri(URI.create(config.apiOrigin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .POST(HttpRequest.BodyPublishers.ofString(Json.encode(body)))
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
            in 200..299 -> runCatching { Json.parse(response.body()) }
                .getOrNull() as? Map<*, *> ?: emptyMap<String, Any?>()
            // Backend deliberately does not distinguish why a
            // code/refresh was rejected; neither do we.
            401, 400 -> throw AccountException(invalidKind, invalidMessage)
            429 -> throw AccountException(
                AccountErrorKind.RATE_LIMITED, "操作太频繁，请稍后再试。",
            )
            // Flag off (desktop_login_unavailable) or backend down:
            // say the feature is not available yet, plainly.
            503 -> throw AccountException(
                AccountErrorKind.UNAVAILABLE,
                "网页登录暂未开启，请先用邮箱和密码登录。",
            )
            in 500..599 -> throw AccountException.unavailable()
            else -> throw AccountException.protocol()
        }
    }

    private companion object {
        const val MAX_BODY_BYTES = 65_536

        /** 15min contract TTL + clock-skew allowance. */
        const val MAX_ACCESS_TTL_SECONDS = 20 * 60L
        val ACCESS_PATTERN = Regex("^fldt_[A-Za-z0-9_-]{43}$")
        val REFRESH_PATTERN = Regex("^fldtr_[A-Za-z0-9_-]{43}$")
    }
}

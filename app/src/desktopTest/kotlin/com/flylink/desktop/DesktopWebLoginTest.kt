package com.flylink.desktop

import com.flylink.desktop.account.AccountController
import com.flylink.desktop.account.AccountErrorKind
import com.flylink.desktop.account.AccountException
import com.flylink.desktop.account.AuthGateway
import com.flylink.desktop.account.AuthOutcome
import com.flylink.desktop.account.AuthTokens
import com.flylink.desktop.account.DesktopWebLoginGateway
import com.flylink.desktop.account.DesktopWebLoginPkce
import com.flylink.desktop.account.HttpDesktopWebLoginGateway
import com.flylink.desktop.account.LoopbackCallbackServer
import com.flylink.desktop.account.PortalApi
import com.flylink.desktop.account.WebLoginRunner
import com.flylink.desktop.account.WebLoginSession
import com.flylink.shared.core.account.AuthKind
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.MemorySecureSessionStore
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.SubscriptionNodes
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.StoredSession
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val ACCESS = "fldt_" + "a".repeat(43)
private val REFRESH = "fldtr_" + "b".repeat(43)
private val REFRESH2 = "fldtr_" + "c".repeat(43)

private fun webSession(refresh: String = REFRESH) = WebLoginSession(
    AuthTokens(ACCESS, refresh, 900), "acc-1", "yi@example.com",
)

private fun rawGet(port: Int, target: String): String {
    Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 5_000
        socket.getOutputStream().write(
            "GET $target HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII),
        )
        socket.getOutputStream().flush()
        return socket.getInputStream().readBytes()
            .toString(StandardCharsets.UTF_8)
    }
}

class DesktopWebLoginPkceTest {
    @Test
    fun pkceAndStateShapesAndPortalUrl() {
        val challenge = DesktopWebLoginPkce.generate()
        val b64url43 = Regex("^[A-Za-z0-9_-]{43}$")
        assertTrue(b64url43.matches(challenge.state))
        assertTrue(b64url43.matches(challenge.codeVerifier))
        // S256: challenge is base64url(SHA-256(verifier)).
        val expected = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(
                MessageDigest.getInstance("SHA-256").digest(
                    challenge.codeVerifier
                        .toByteArray(StandardCharsets.US_ASCII),
                ),
            )
        assertEquals(expected, challenge.codeChallenge)
        // Fresh material per attempt.
        val other = DesktopWebLoginPkce.generate()
        assertFalse(challenge.state == other.state)
        assertFalse(challenge.codeVerifier == other.codeVerifier)
        assertEquals(
            "https://web.flinkvpn.com/#portal=desktop-login" +
                "&state=${challenge.state}" +
                "&challenge=${challenge.codeChallenge}&port=49152",
            DesktopWebLoginPkce.portalUrl(
                "https://web.flinkvpn.com/", challenge, 49152,
            ),
        )
        // Secrets never render via toString.
        assertFalse(challenge.toString().contains(challenge.state))
    }
}

class LoopbackCallbackServerTest {
    @Test
    fun validCallbackReturnsCodeAndStaticSuccessPage() {
        val server = LoopbackCallbackServer("state-abc", 10_000)
        assertTrue(server.port in 1024..65535)
        val result = AtomicReference<String>()
        val thread = Thread { result.set(server.awaitCode()) }
        thread.start()
        // Stray probe first: 404, wait continues.
        val stray = rawGet(server.port, "/favicon.ico")
        assertTrue(stray.startsWith("HTTP/1.1 404"))
        val response = rawGet(
            server.port, "/callback?code=code-123&state=state-abc",
        )
        assertTrue(response.startsWith("HTTP/1.1 200"))
        assertTrue("登录成功" in response)
        // Static page: no script, no external reference, and the
        // callback parameters are not echoed.
        assertFalse("<script" in response.lowercase())
        assertFalse("http://" in response || "https://" in response)
        assertFalse("code-123" in response)
        assertTrue("Cache-Control: no-store" in response)
        thread.join(5_000)
        assertEquals("code-123", result.get())
    }

    @Test
    fun wrongStateOrMissingCodeFailsAttempt() {
        val server = LoopbackCallbackServer("state-abc", 10_000)
        val failure = AtomicReference<Throwable>()
        val thread = Thread {
            runCatching { server.awaitCode() }
                .onFailure { failure.set(it) }
        }
        thread.start()
        val response = rawGet(
            server.port, "/callback?code=code-123&state=WRONG",
        )
        assertTrue(response.startsWith("HTTP/1.1 400"))
        thread.join(5_000)
        val error = failure.get() as AccountException
        assertEquals(AccountErrorKind.LOGIN_FAILED, error.kind)
    }

    @Test
    fun timeoutAndCancelBothUnblock() {
        val timedOut = LoopbackCallbackServer("s", 300)
        val error = assertFailsWith<AccountException> {
            timedOut.awaitCode()
        }
        assertTrue("超时" in (error.message ?: ""))

        val cancelled = LoopbackCallbackServer("s", 60_000)
        val failure = AtomicReference<Throwable>()
        val thread = Thread {
            runCatching { cancelled.awaitCode() }
                .onFailure { failure.set(it) }
        }
        thread.start()
        Thread.sleep(150)
        cancelled.close()
        thread.join(5_000)
        assertFalse(thread.isAlive)
        assertTrue(failure.get() is AccountException)
    }
}

class HttpDesktopWebLoginGatewayTest {
    private class StubBackend(
        var status: Int = 200,
        var body: String = "{}",
    ) {
        val paths = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val authorizations = mutableListOf<String?>()
        val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            server.createContext("/") { exchange ->
                paths.add(exchange.requestURI.path)
                bodies.add(
                    exchange.requestBody.readBytes()
                        .toString(StandardCharsets.UTF_8),
                )
                authorizations.add(
                    exchange.requestHeaders.getFirst("Authorization"),
                )
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add(
                    "Content-Type", "application/json",
                )
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        val origin: String get() = "http://127.0.0.1:${server.address.port}"
        fun stop() = server.stop(0)
    }

    private fun config(origin: String, isolated: Boolean = false) =
        DesktopBackendConfig(
            isolated = isolated,
            apiOrigin = origin,
            subscriptionOrigins = emptySet(),
            cognitoEndpoint = "",
            cognitoPoolId = "",
            cognitoMainClientId = "",
            cognitoBootstrapClientId = null,
            portalWebOrigin = "https://web.flinkvpn.com",
        )

    private fun sessionBody(refresh: String = REFRESH) =
        """{"accessToken":"$ACCESS","refreshToken":"$refresh",""" +
            """"expiresInSeconds":900,"accountId":"acc-1",""" +
            """"email":"yi@example.com"}"""

    @Test
    fun redeemRefreshRevokeShapesAndNoBearer() {
        val backend = StubBackend(body = sessionBody())
        try {
            val gateway = HttpDesktopWebLoginGateway(config(backend.origin))
            val session = gateway.redeem("code-1", "verifier-1", "state-1")
            assertEquals("acc-1", session.accountId)
            assertEquals("yi@example.com", session.email)
            assertEquals(ACCESS, session.tokens.accessToken)
            assertEquals(REFRESH, session.tokens.refreshToken)
            assertEquals(900, session.tokens.expiresInSeconds)
            assertEquals(
                "/api/write/v1/desktop-login/redeem", backend.paths[0],
            )
            assertEquals(
                """{"code":"code-1","codeVerifier":"verifier-1","state":"state-1"}""",
                backend.bodies[0],
            )

            backend.body = sessionBody(REFRESH2)
            val rotated = gateway.refresh(REFRESH)
            assertEquals(REFRESH2, rotated.refreshToken)
            assertEquals(
                "/api/write/v1/desktop-login/refresh", backend.paths[1],
            )
            assertEquals(
                """{"refreshToken":"$REFRESH"}""", backend.bodies[1],
            )

            backend.body = """{"ok":true}"""
            gateway.revoke(REFRESH2)
            assertEquals(
                "/api/write/v1/desktop-login/revoke", backend.paths[2],
            )
            // The code/refresh in the body is the credential:
            // never an Authorization header on these calls.
            assertTrue(backend.authorizations.all { it == null })
        } finally {
            backend.stop()
        }
    }

    @Test
    fun flagOffAndInvalidAndBadShapeMapping() {
        val backend = StubBackend(
            status = 503,
            body = """{"error":{"code":"desktop_login_unavailable"}}""",
        )
        try {
            val gateway = HttpDesktopWebLoginGateway(config(backend.origin))
            val unavailable = assertFailsWith<AccountException> {
                gateway.redeem("c", "v", "s")
            }
            assertEquals(AccountErrorKind.UNAVAILABLE, unavailable.kind)
            assertTrue("暂未开启" in (unavailable.message ?: ""))

            backend.status = 401
            backend.body = """{"error":{"code":"desktop_login_invalid"}}"""
            val redeemInvalid = assertFailsWith<AccountException> {
                gateway.redeem("c", "v", "s")
            }
            assertEquals(AccountErrorKind.LOGIN_FAILED, redeemInvalid.kind)
            val refreshInvalid = assertFailsWith<AccountException> {
                gateway.refresh(REFRESH)
            }
            assertEquals(
                AccountErrorKind.SESSION_EXPIRED, refreshInvalid.kind,
            )

            // A non-desktop-session token shape is never accepted.
            backend.status = 200
            backend.body = sessionBody().replace(ACCESS, "not-a-fldt")
            val badShape = assertFailsWith<AccountException> {
                gateway.redeem("c", "v", "s")
            }
            assertEquals(AccountErrorKind.PROTOCOL, badShape.kind)
        } finally {
            backend.stop()
        }
    }

    @Test
    fun isolatedGatewayRefusesToSend() {
        val backend = StubBackend(body = sessionBody())
        try {
            val gateway = HttpDesktopWebLoginGateway(
                config(backend.origin, isolated = true),
            )
            assertFailsWith<AccountException> {
                gateway.redeem("c", "v", "s")
            }
            assertFailsWith<AccountException> { gateway.refresh(REFRESH) }
            assertFailsWith<AccountException> { gateway.revoke(REFRESH) }
            assertTrue(backend.paths.isEmpty())
        } finally {
            backend.stop()
        }
    }
}

// --- controller-level fakes -------------------------------------------

private class StubCognitoAuth : AuthGateway {
    var refreshCalls = 0
    override fun login(email: String, password: String): AuthOutcome =
        AuthOutcome.Authenticated(AuthTokens("cog-access", "cog-refresh", 3600))
    override fun totp(
        cognitoSession: String,
        username: String,
        code: String,
    ): AuthTokens = AuthTokens("cog-access", "cog-refresh", 3600)
    override fun refresh(refreshToken: String): AuthTokens {
        refreshCalls++
        return AuthTokens("cog-access-2", "cog-refresh-2", 3600)
    }
}

private class StubWebGateway : DesktopWebLoginGateway {
    var refreshCalls = 0
    val revoked = mutableListOf<String>()
    override fun redeem(
        code: String,
        codeVerifier: String,
        state: String,
    ): WebLoginSession = webSession()
    override fun refresh(refreshToken: String): AuthTokens {
        refreshCalls++
        return AuthTokens(ACCESS, REFRESH2, 900)
    }
    override fun revoke(refreshToken: String) {
        synchronized(revoked) { revoked.add(refreshToken) }
    }
}

private class WebStubApi : PortalApi {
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
    ): SubscriptionNodes = SubscriptionNodes(emptyList(), emptyMap())
}

private class StubRunner(
    var session: WebLoginSession = webSession(),
    var blockLatch: CountDownLatch? = null,
) : WebLoginRunner {
    var runCalls = 0
    var cancelCalls = 0
    var lastOrigin: String? = null
    override fun run(
        portalWebOrigin: String,
        openUrl: (String) -> Unit,
    ): WebLoginSession {
        runCalls++
        lastOrigin = portalWebOrigin
        blockLatch?.await(10, TimeUnit.SECONDS)
        return session
    }
    override fun cancel() {
        cancelCalls++
    }
}

private fun awaitState(
    controller: AccountController,
    timeoutMs: Long = 5_000,
    condition: (AccountUiState) -> Boolean,
): AccountUiState {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        val state = controller.currentState()
        if (condition(state)) return state
        Thread.sleep(20)
    }
    return controller.currentState()
}

class AccountControllerWebLoginTest {
    private fun controller(
        store: MemorySecureSessionStore = MemorySecureSessionStore(),
        cognito: StubCognitoAuth = StubCognitoAuth(),
        web: StubWebGateway = StubWebGateway(),
        runner: StubRunner = StubRunner(),
        config: DesktopBackendConfig = DesktopBackendConfig.production(),
        opened: MutableList<String> = mutableListOf(),
    ): AccountController = AccountController(
        auth = cognito,
        api = WebStubApi(),
        store = store,
        openUrl = { opened.add(it) },
        onState = {},
        config = config,
        webLogin = web,
        webLoginRunner = runner,
    )

    @Test
    fun webLoginSignsInAndPersistsAuthKindWeb() {
        val store = MemorySecureSessionStore()
        val cognito = StubCognitoAuth()
        val runner = StubRunner()
        val controller = controller(store, cognito, runner = runner)
        controller.loginWithWeb()
        val state = awaitState(controller) { it.signedIn }
        assertTrue(state.signedIn, "state=$state")
        assertFalse(state.webLoginWaiting)
        assertEquals("yi@example.com", state.email)
        assertEquals(1, runner.runCalls)
        assertEquals("https://web.flinkvpn.com", runner.lastOrigin)
        // Remembered by default, kind=web, refresh is the fldtr_.
        val stored = store.loadSession()!!
        assertEquals(AuthKind.WEB, stored.authKind)
        assertEquals(REFRESH, stored.refreshToken)
        assertTrue(stored.rememberMe)
        assertEquals(0, cognito.refreshCalls)
    }

    @Test
    fun restoreWebSessionRefreshesViaWebEndpointOnly() {
        val store = MemorySecureSessionStore()
        store.saveSession(
            StoredSession(
                email = "yi@example.com",
                accountId = "acc-1",
                refreshToken = REFRESH,
                savedAtEpochMs = System.currentTimeMillis(),
                rememberMe = true,
                authKind = AuthKind.WEB,
            ),
        )
        val cognito = StubCognitoAuth()
        val web = StubWebGateway()
        val controller = controller(store, cognito, web)
        controller.restore()
        val state = awaitState(controller) { it.signedIn }
        assertTrue(state.signedIn, "state=$state")
        assertEquals(1, web.refreshCalls)
        assertEquals(0, cognito.refreshCalls)
        // Rotation persisted, still kind=web.
        val stored = store.loadSession()!!
        assertEquals(AuthKind.WEB, stored.authKind)
        assertEquals(REFRESH2, stored.refreshToken)
    }

    @Test
    fun logoutRevokesWebSessionBestEffort() {
        val store = MemorySecureSessionStore()
        val web = StubWebGateway()
        val controller = controller(store, web = web)
        controller.loginWithWeb()
        assertTrue(awaitState(controller) { it.signedIn }.signedIn)
        controller.logout()
        assertFalse(controller.currentState().signedIn)
        assertNull(store.loadSession())
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline &&
            synchronized(web.revoked) { web.revoked.isEmpty() }
        ) {
            Thread.sleep(20)
        }
        assertEquals(
            listOf(REFRESH),
            synchronized(web.revoked) { web.revoked.toList() },
        )
    }

    @Test
    fun isolatedModeBlocksWebLogin() {
        val runner = StubRunner()
        val isolated = DesktopBackendConfig(
            isolated = true,
            apiOrigin = "http://127.0.0.1:9999",
            subscriptionOrigins = emptySet(),
            cognitoEndpoint = "",
            cognitoPoolId = "",
            cognitoMainClientId = "",
            cognitoBootstrapClientId = null,
            portalWebOrigin = null,
        )
        val controller = controller(runner = runner, config = isolated)
        controller.loginWithWeb()
        val state = controller.currentState()
        assertFalse(state.signedIn)
        assertFalse(state.webLoginWaiting)
        assertTrue("隔离模式不启用网页登录" in (state.error ?: ""))
        assertEquals(0, runner.runCalls)
    }

    @Test
    fun cancelWaitingWebLoginRevokesLateRedeem() {
        val latch = CountDownLatch(1)
        val runner = StubRunner(blockLatch = latch)
        val web = StubWebGateway()
        val controller = controller(web = web, runner = runner)
        controller.loginWithWeb()
        assertTrue(
            awaitState(controller) { it.webLoginWaiting }.webLoginWaiting,
        )
        controller.cancelWebLogin()
        val state = controller.currentState()
        assertFalse(state.webLoginWaiting)
        assertFalse(state.signedIn)
        assertEquals(1, runner.cancelCalls)
        // The browser confirm lands after cancel: the redeemed
        // session is revoked, not signed in.
        latch.countDown()
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline &&
            synchronized(web.revoked) { web.revoked.isEmpty() }
        ) {
            Thread.sleep(20)
        }
        assertEquals(
            listOf(REFRESH),
            synchronized(web.revoked) { web.revoked.toList() },
        )
        assertFalse(controller.currentState().signedIn)
    }
}

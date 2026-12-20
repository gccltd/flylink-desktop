package com.flylink.desktop

import com.flylink.desktop.account.AccountErrorKind
import com.flylink.desktop.account.AccountException
import com.flylink.desktop.account.AuthOutcome
import com.flylink.desktop.account.IsoLoginAuthGateway
import com.flylink.desktop.account.portalApiPath
import com.flylink.shared.core.account.BackendConfigResult
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.parseBackendConfig
import com.flylink.shared.core.ipc.Json
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Isolated-only login gateway against a real loopback HTTP server:
 * request shape, success token handling, indistinguishable 401,
 * backend-not-isolated 503, malformed success bodies, and the
 * fail-closed refusal to run under a production config.
 */
class IsoLoginAuthTest {

    private class StubBackend(
        var status: Int = 200,
        var body: String = "",
    ) {
        var hits = 0
        var method: String? = null
        var path: String? = null
        var authorization: String? = null
        var requestBody: String? = null

        private val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val origin: String get() = "http://127.0.0.1:${server.address.port}"

        fun start(): StubBackend {
            server.createContext("/") { exchange ->
                hits++
                method = exchange.requestMethod
                path = exchange.requestURI.path
                authorization =
                    exchange.requestHeaders.getFirst("Authorization")
                requestBody =
                    exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                val bytes = body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set(
                    "Content-Type", "application/json",
                )
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            return this
        }

        fun stop() = server.stop(0)
    }

    private fun isolatedConfig(origin: String): DesktopBackendConfig =
        (parseBackendConfig(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to origin,
            ),
        ) as BackendConfigResult.Ok).config

    private fun successBody(expiresAtMs: Long): String =
        """{"access_token":"iso-token-1","token_type":"Bearer",""" +
            """"expires_at_ms":$expiresAtMs,""" +
            """"account_id":"acct-iso-1","username":"iso-tester"}"""

    @Test
    fun loginPostsUsernamePasswordAndAcceptsOneHourToken() {
        val now = 1_700_000_000_000L
        val backend = StubBackend(body = successBody(now + 3_600_000)).start()
        try {
            val gateway = IsoLoginAuthGateway(
                config = isolatedConfig(backend.origin),
                nowMs = { now },
            )
            val outcome = gateway.login("iso-tester", "pw-not-logged")
            val tokens = (outcome as AuthOutcome.Authenticated).tokens
            assertEquals("iso-token-1", tokens.accessToken)
            // No refresh token: expiry means signing in again.
            assertNull(tokens.refreshToken)
            assertEquals(3600L, tokens.expiresInSeconds)
            assertEquals("POST", backend.method)
            assertEquals("/api/desktop/iso-login", backend.path)
            // Login itself carries no Bearer token.
            assertNull(backend.authorization)
            val sent = Json.parse(backend.requestBody!!) as Map<*, *>
            assertEquals(setOf("username", "password"), sent.keys)
            assertEquals("iso-tester", sent["username"])
            assertEquals("pw-not-logged", sent["password"])
        } finally {
            backend.stop()
        }
    }

    @Test
    fun wrongCredentialsAreOneIndistinguishable401() {
        val backend = StubBackend(
            status = 401,
            body = """{"error":{"code":"invalid_credentials",""" +
                """"message":"invalid username or password"}}""",
        ).start()
        try {
            val gateway = IsoLoginAuthGateway(
                config = isolatedConfig(backend.origin),
            )
            val e = assertFailsWith<AccountException> {
                gateway.login("iso-tester", "wrong-pw")
            }
            assertEquals(AccountErrorKind.LOGIN_FAILED, e.kind)
            assertTrue(e.message!!.contains("用户名或密码不正确"))
            assertFalse(e.message!!.contains("wrong-pw"))
        } finally {
            backend.stop()
        }
    }

    @Test
    fun backendWithoutIsoLoginIsUnavailableNotBadCredentials() {
        val backend = StubBackend(
            status = 503,
            body = """{"error":{"code":"ISO_LOGIN_UNAVAILABLE",""" +
                """"message":"isolated login is unavailable"}}""",
        ).start()
        try {
            val gateway = IsoLoginAuthGateway(
                config = isolatedConfig(backend.origin),
            )
            val e = assertFailsWith<AccountException> {
                gateway.login("iso-tester", "pw")
            }
            assertEquals(AccountErrorKind.UNAVAILABLE, e.kind)
            assertTrue(e.message!!.contains("未开启隔离登录"))
        } finally {
            backend.stop()
        }
    }

    @Test
    fun malformedSuccessBodiesAreProtocolErrors() {
        val now = 1_700_000_000_000L
        val backend = StubBackend().start()
        try {
            val gateway = IsoLoginAuthGateway(
                config = isolatedConfig(backend.origin),
                nowMs = { now },
            )
            for (body in listOf(
                // Missing token.
                """{"token_type":"Bearer","expires_at_ms":${now + 3_600_000}}""",
                // Already expired.
                successBody(now - 1_000),
                // Implausibly long-lived (backend cap is 2h).
                successBody(now + 24 * 3_600_000),
                // Not a Bearer token.
                """{"access_token":"t","token_type":"MAC",""" +
                    """"expires_at_ms":${now + 3_600_000},""" +
                    """"username":"iso-tester"}""",
                // Authenticated someone else.
                """{"access_token":"t","token_type":"Bearer",""" +
                    """"expires_at_ms":${now + 3_600_000},""" +
                    """"username":"someone-else"}""",
                "not json",
            )) {
                backend.body = body
                val e = assertFailsWith<AccountException> {
                    gateway.login("iso-tester", "pw")
                }
                assertEquals(AccountErrorKind.PROTOCOL, e.kind, body)
            }
        } finally {
            backend.stop()
        }
    }

    @Test
    fun productionConfigRefusesToSendAnything() {
        val backend = StubBackend(body = successBody(0)).start()
        try {
            // Wiring mistake simulation: iso gateway, production
            // config. It must refuse before any request is sent, so
            // a password can never reach the production origin.
            val gateway = IsoLoginAuthGateway(
                config = DesktopBackendConfig.production(),
            )
            val e = assertFailsWith<AccountException> {
                gateway.login("iso-tester", "pw")
            }
            assertEquals(AccountErrorKind.UNAVAILABLE, e.kind)
            assertEquals(0, backend.hits)
        } finally {
            backend.stop()
        }
    }

    @Test
    fun portalPathsMatchBackendShape() {
        // Production relay shapes, byte-for-byte as before.
        assertEquals(
            "/api/read/v1/me",
            portalApiPath(isolated = false, write = false, "/me"),
        )
        assertEquals(
            "/api/write/v1/me/subscription/generate",
            portalApiPath(
                isolated = false, write = true,
                "/me/subscription/generate",
            ),
        )
        // Isolated origin is the Worker itself: same handlers at
        // /v1/... (the relay prefixes 404 there, verified live).
        assertEquals(
            "/v1/me",
            portalApiPath(isolated = true, write = false, "/me"),
        )
        assertEquals(
            "/v1/me/entitlements",
            portalApiPath(
                isolated = true, write = false, "/me/entitlements",
            ),
        )
        assertEquals(
            "/v1/me/subscription/generate",
            portalApiPath(
                isolated = true, write = true,
                "/me/subscription/generate",
            ),
        )
    }

    @Test
    fun noRefreshAndNoTotpInIsolatedMode() {
        val backend = StubBackend().start()
        try {
            val gateway = IsoLoginAuthGateway(
                config = isolatedConfig(backend.origin),
            )
            val refresh = assertFailsWith<AccountException> {
                gateway.refresh("anything")
            }
            assertEquals(AccountErrorKind.SESSION_EXPIRED, refresh.kind)
            val totp = assertFailsWith<AccountException> {
                gateway.totp("session", "iso-tester", "123456")
            }
            assertEquals(AccountErrorKind.PROTOCOL, totp.kind)
            assertEquals(0, backend.hits)
        } finally {
            backend.stop()
        }
    }
}

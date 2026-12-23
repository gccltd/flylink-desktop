package com.flylink.shared.core.account

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackendConfigTest {

    private fun ok(env: Map<String, String>): DesktopBackendConfig =
        when (val r = parseBackendConfig(env)) {
            is BackendConfigResult.Ok -> r.config
            is BackendConfigResult.Invalid ->
                error("expected Ok, got Invalid: ${r.message}")
        }

    private fun invalid(env: Map<String, String>): String =
        when (val r = parseBackendConfig(env)) {
            is BackendConfigResult.Ok ->
                error("expected Invalid, got Ok: ${r.config.logLabel}")
            is BackendConfigResult.Invalid -> r.message
        }

    @Test
    fun noEnvironmentIsProductionUnchanged() {
        val config = ok(emptyMap())
        assertFalse(config.isolated)
        assertEquals("https://portal.gccwebos.com", config.apiOrigin)
        assertEquals(
            setOf("https://sub.flinkvpn.com", "https://sub.gccwebos.com"),
            config.subscriptionOrigins,
        )
        assertEquals(PortalConfig.COGNITO_ENDPOINT, config.cognitoEndpoint)
        assertEquals(PortalConfig.COGNITO_USER_POOL_ID, config.cognitoPoolId)
        assertEquals(
            PortalConfig.COGNITO_BOOTSTRAP_CLIENT_ID,
            config.cognitoBootstrapClientId,
        )
        assertEquals("https://web.flinkvpn.com", config.portalWebOrigin)
        assertNull(config.bannerLabel)
        assertEquals("production", config.storageNamespace)
        // Production login is Cognito, never iso-login.
        assertFalse(config.usesIsoLogin)
    }

    @Test
    fun loopbackIsolationPointsEverySurfaceAtIsolatedBackend() {
        val config = ok(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:8787",
            ),
        )
        assertTrue(config.isolated)
        assertEquals("http://127.0.0.1:8787", config.apiOrigin)
        // Allowlist is isolated-only: production sub.* excluded.
        assertEquals(
            setOf("http://127.0.0.1:8787"),
            config.subscriptionOrigins,
        )
        assertEquals(
            "http://127.0.0.1:8787/api/desktop/grant-keys",
            config.grantKeysUrl,
        )
        // No isolated Portal configured: blocked, not production.
        assertNull(config.portalWebOrigin)
        assertTrue(config.bannerLabel!!.contains("隔离模式"))
        assertTrue(config.bannerLabel!!.contains("127.0.0.1:8787"))
        assertTrue(config.storageNamespace.startsWith("isolated-"))
        // Isolated login is iso-login only; no Cognito identity is
        // carried, so the production pool is unreachable from here.
        assertTrue(config.usesIsoLogin)
        assertEquals(
            "http://127.0.0.1:8787/api/desktop/iso-login",
            config.isoLoginUrl,
        )
        assertEquals("", config.cognitoEndpoint)
        assertEquals("", config.cognitoPoolId)
        assertEquals("", config.cognitoMainClientId)
        assertNull(config.cognitoBootstrapClientId)
        assertTrue(config.logLabel.contains("login=iso-login"))
    }

    @Test
    fun ownSubdomainAndSeparateSubscriptionOrigin() {
        val config = ok(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to "https://iso.gccwebos.com/",
                "FLYLINK_ISOLATED_SUBSCRIPTION_ORIGIN" to
                    "https://iso-sub.flinkvpn.com",
                "FLYLINK_ISOLATED_PORTAL_WEB_ORIGIN" to
                    "https://iso-web.gccwebos.com",
            ),
        )
        assertEquals("https://iso.gccwebos.com", config.apiOrigin)
        assertEquals(
            setOf(
                "https://iso.gccwebos.com",
                "https://iso-sub.flinkvpn.com",
            ),
            config.subscriptionOrigins,
        )
        assertEquals(
            "https://iso-web.gccwebos.com/#portal=wallet",
            PortalDestination.RECHARGE.urlFor(config.portalWebOrigin!!),
        )
    }

    @Test
    fun isolatedCognitoVarsAreRejectedNotIgnored() {
        // Full former "isolated Cognito group": still refused —
        // isolated login is iso-login, and silently ignoring these
        // would let the operator believe a different login path
        // is in effect.
        val message = invalid(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to "http://localhost:8787",
                "FLYLINK_ISOLATED_COGNITO_ENDPOINT" to
                    "https://cognito-idp.ap-northeast-1.amazonaws.com",
                "FLYLINK_ISOLATED_COGNITO_POOL_ID" to
                    "ap-northeast-1_IsoPool123",
                "FLYLINK_ISOLATED_COGNITO_MAIN_CLIENT_ID" to
                    "isoMainClient123456",
            ),
        )
        assertTrue(message.contains("iso-login"))
        assertTrue(message.contains("不会回退到生产"))
        // A single stray Cognito variable is refused the same way.
        invalid(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:8787",
                "FLYLINK_ISOLATED_COGNITO_BOOTSTRAP_CLIENT_ID" to
                    "isoBootstrap123456",
            ),
        )
    }

    @Test
    fun partialOrUnswitchedIsolationFailsClosed() {
        // Origin without the master switch: never silently production.
        assertTrue(
            invalid(
                mapOf(
                    "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:8787",
                ),
            ).contains("不会回退到生产"),
        )
        // Master switch without an origin.
        invalid(mapOf("FLYLINK_ISOLATED_BACKEND" to "1"))
        // Unrecognised master value.
        invalid(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "yes",
                "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:8787",
            ),
        )
        // Any Cognito variable in isolated mode: iso-login only.
        invalid(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:8787",
                "FLYLINK_ISOLATED_COGNITO_POOL_ID" to
                    "ap-northeast-1_IsoPool123",
            ),
        )
    }

    @Test
    fun nonIsolatedOriginsAreRejected() {
        for (origin in listOf(
            "https://evil.example.com",
            "http://portal.gccwebos.com", // http only on loopback
            "https://portal.gccwebos.com.evil.example.com",
            "http://192.168.1.10:8787", // LAN is not loopback
            "https://iso.gccwebos.com/some/path",
            "https://user@iso.gccwebos.com",
            "127.0.0.1:8787",
        )) {
            invalid(
                mapOf(
                    "FLYLINK_ISOLATED_BACKEND" to "1",
                    "FLYLINK_ISOLATED_API_ORIGIN" to origin,
                ),
            )
        }
    }

    @Test
    fun grantNodeIdAlignsWithBackendMatching() {
        // ASCII name: sent verbatim, backend matches server.name.
        assertEquals("iso-jp-01", grantNodeIdFor(null, "iso-jp-01"))
        assertEquals("JP.Tokyo:01", grantNodeIdFor(null, "JP.Tokyo:01"))
        // Explicit stable id wins over the display name.
        assertEquals(
            "srv-123",
            grantNodeIdFor("srv-123", "日本东京 01"),
        )
        // Real production names (Chinese / bracketed / spaces) go
        // verbatim; the server matches server.name in the entitled
        // set and decides. Never the fingerprint, never mangled.
        assertEquals("日本东京 01", grantNodeIdFor(null, "日本东京 01"))
        assertEquals(
            "US-专线优化-vless",
            grantNodeIdFor(null, "US-专线优化-vless"),
        )
        assertEquals(
            "[3P] HK 1 | Hong Kong 03",
            grantNodeIdFor(null, "[3P] HK 1 | Hong Kong 03"),
        )
        // A bad explicit id falls back to the verbatim name.
        assertEquals("日本东京 01", grantNodeIdFor("bad id!", "日本东京 01"))
        // Overlong / control-char / blank names stay unaddressable.
        assertNull(grantNodeIdFor(null, "a".repeat(129)))
        assertNull(grantNodeIdFor(null, "bad\nname"))
        assertNull(grantNodeIdFor(null, "  "))
    }

    @Test
    fun clashArtifactGrantNodeIds() {
        val yaml = """
            proxies:
              - name: iso-jp-01
                type: vless
                server: 127.0.0.1
                port: 8443
              - name: "日本东京 01"
                type: vless
                server: jp1.example.com
                port: 443
                x-flylink-node-id: srv-jp-1
                reality-opts:
                  public-key: abc
                  short-id: def
              - name: "新加坡 01"
                type: hysteria2
                server: sg1.example.com
                port: 8443
                ws-opts:
                  id: nested-must-not-win
              - {name: iso-sg-01, type: ss, server: 127.0.0.1, port: 8388, id: srv-sg-1}
        """.trimIndent()
        val nodes = parseClashNodes(yaml)
        assertEquals(4, nodes.size)
        assertEquals("iso-jp-01", nodes[0].grantNodeId)
        assertEquals("srv-jp-1", nodes[1].grantNodeId)
        // Nested id ignored; Chinese name goes verbatim.
        assertEquals("新加坡 01", nodes[2].grantNodeId)
        assertEquals("srv-sg-1", nodes[3].grantNodeId)
        // Local fingerprint ids stay distinct from wire node_ids.
        assertTrue(nodes.all { it.id.startsWith("node-") })
        assertTrue(nodes.none { it.grantNodeId == it.id })
    }

    @Test
    fun nodeRegionFromFlagEmojiCodeAndWords() {
        // Real lucky names: flag emoji renders as bare letters in some
        // fonts; the region must come from the emoji / code token.
        assertEquals("US", nodeRegion("\uD83C\uDDFA\uD83C\uDDF8 US-专线优化-vless")?.code)
        assertEquals("HK", nodeRegion("[3P] HK 1 | \uD83C\uDDED\uD83C\uDDF0Hong Kong 03")?.code)
        assertEquals("HK", nodeRegion("iso-hk-01")?.code)
        assertEquals("JP", nodeRegion("日本 · 东京 01")?.code)
        assertEquals("JP", nodeRegion("JP.Tokyo:01")?.code)
        assertNull(nodeRegion("专线优化 01"))
        assertNull(nodeRegion("Premium node"))
    }

    @Test
    fun nodeDisplayNameStripsFlagLettersAndPrefixesRegion() {
        assertEquals(
            "美国 · 专线优化-vless",
            nodeDisplayName("\uD83C\uDDFA\uD83C\uDDF8 US-专线优化-vless", chinese = true),
        )
        assertEquals(
            "[3P] HK 1 | Hong Kong 03",
            nodeDisplayName("[3P] HK 1 | \uD83C\uDDED\uD83C\uDDF0Hong Kong 03", chinese = true),
        )
        assertEquals("日本 · 东京 01", nodeDisplayName("日本 · 东京 01", chinese = true))
        assertEquals("香港 · iso-hk-01", nodeDisplayName("iso-hk-01", chinese = true))
        assertEquals("专线优化 01", nodeDisplayName("专线优化 01", chinese = true))
    }

    @Test
    fun filterNodesMatchesRegion() {
        val nodes = listOf(
            NodeItem("1", "\uD83C\uDDFA\uD83C\uDDF8 US-专线优化-vless", "vless", true, false),
            NodeItem("2", "[3P] HK 1 | Hong Kong 03", "vless", true, false),
        )
        assertEquals(listOf("1"), filterNodes(nodes, "美国").map { it.id })
        assertEquals(listOf("2"), filterNodes(nodes, "香港").map { it.id })
        assertEquals(listOf("2"), filterNodes(nodes, "hk").map { it.id })
    }
}

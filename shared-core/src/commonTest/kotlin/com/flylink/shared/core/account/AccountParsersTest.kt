package com.flylink.shared.core.account

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountParsersTest {
    private val now = parseIso8601ToEpochMs("2026-12-19T00:00:00.000Z")!!

    @Test
    fun meRequiresActiveAccount() {
        assertEquals(
            "acc-1",
            parseMeAccountId("""{"account":{"id":"acc-1","status":"active"}}"""),
        )
        assertNull(
            parseMeAccountId("""{"account":{"id":"acc-1","status":"disabled"}}"""),
        )
        assertNull(parseMeAccountId("""{"nope":true}"""))
        assertNull(parseMeAccountId("not json"))
    }

    @Test
    fun subscriptionJoinsUsageByEntitlement() {
        val entitlements = """
            {"entitlements":[{
              "id":"ent-1","plan":"monthly_basic","status":"active",
              "validFrom":"2026-12-01T00:00:00.000Z",
              "validUntil":"2027-01-01T00:00:00.000Z",
              "maxDevices":3,"trafficLimitBytes":107374182400
            }]}
        """.trimIndent()
        val usage = """
            {"usage":[{
              "entitlementId":"ent-1","uploadBytes":1024,
              "downloadBytes":2048,"totalBytes":3072,
              "lastObservedAt":"2026-12-18T12:00:00.000Z"
            }],"quotas":[]}
        """.trimIndent()
        val snap = parseSubscription(entitlements, usage, now)
        assertEquals(PlanState.ACTIVE, snap.state)
        assertEquals("基础月付", snap.planLabel)
        assertEquals(107374182400L, snap.totalBytes)
        assertEquals(3072L, snap.usedBytes)
        assertEquals(107374182400L - 3072L, snap.remainingBytes)
        assertEquals(3, snap.maxDevices)
        assertTrue(snap.usable)
    }

    @Test
    fun subscriptionStatesAreHonest() {
        // No entitlement -> NONE, never an example plan.
        assertEquals(
            PlanState.NONE,
            parseSubscription("""{"entitlements":[]}""", null, now).state,
        )
        // Expired window -> EXPIRED even if status still says active.
        val expired = parseSubscription(
            """{"entitlements":[{"id":"e","plan":"yearly","status":"active",
              "validFrom":"2025-01-01T00:00:00Z",
              "validUntil":"2026-01-01T00:00:00Z",
              "trafficLimitBytes":1000}]}""",
            null, now,
        )
        assertEquals(PlanState.EXPIRED, expired.state)
        // Usage missing -> null (unknown), not zero.
        assertNull(expired.usedBytes)
        assertNull(expired.remainingBytes)
        // Exhausted measured usage.
        val exhausted = parseSubscription(
            """{"entitlements":[{"id":"e","plan":"monthly_plus",
              "status":"active","validFrom":"2026-12-01T00:00:00Z",
              "validUntil":"2027-01-01T00:00:00Z",
              "trafficLimitBytes":1000}]}""",
            """{"usage":[{"entitlementId":"e","totalBytes":1000}]}""",
            now,
        )
        assertEquals(PlanState.EXHAUSTED, exhausted.state)
        assertEquals(0L, exhausted.remainingBytes)
        // Limit 0 means unlimited on the server.
        val unlimited = parseSubscription(
            """{"entitlements":[{"id":"e","plan":"yearly","status":"active",
              "validFrom":"2026-12-01T00:00:00Z",
              "validUntil":"2027-12-01T00:00:00Z",
              "trafficLimitBytes":0}]}""",
            """{"usage":[{"entitlementId":"e","totalBytes":42}]}""",
            now,
        )
        assertTrue(unlimited.unlimited)
        assertNull(unlimited.totalBytes)
        assertEquals(42L, unlimited.usedBytes)
        // Disabled status inside window.
        val disabled = parseSubscription(
            """{"entitlements":[{"id":"e","plan":"trial","status":"disabled",
              "validFrom":"2026-12-01T00:00:00Z",
              "validUntil":"2027-01-01T00:00:00Z",
              "trafficLimitBytes":1000}]}""",
            null, now,
        )
        assertEquals(PlanState.DISABLED, disabled.state)
    }

    @Test
    fun brokenJsonIsNotConfirmedNoPlan() {
        assertEquals(
            PlanState.UNKNOWN,
            parseSubscription("not json", null, now).state,
        )
        assertEquals(
            PlanState.UNKNOWN,
            parseSubscription("""{"nope":true}""", null, now).state,
        )
        assertEquals(
            PlanState.UNKNOWN,
            parseSubscription("""{"entitlements":"oops"}""", null, now).state,
        )
    }

    @Test
    fun missingFieldIsNotConfirmedNoPlan() {
        // Row exists but plan/status missing: unknown, never "no plan".
        assertEquals(
            PlanState.UNKNOWN,
            parseSubscription(
                """{"entitlements":[{"id":"e"}]}""", null, now,
            ).state,
        )
        assertEquals(
            PlanState.UNKNOWN,
            parseSubscription(
                """{"entitlements":[{"id":"e","status":"active"}]}""",
                null, now,
            ).state,
        )
        // Confirmed empty list is still NONE (control).
        assertEquals(
            PlanState.NONE,
            parseSubscription("""{"entitlements":[]}""", null, now).state,
        )
    }

    @Test
    fun unknownPlanIdIsNotShownRaw() {
        assertEquals("订阅套餐", planLabel("internal_sku_42"))
        assertEquals("基础月付", planLabel("monthly_basic"))
        assertEquals("标准月付", planLabel("monthly_plus"))
        assertEquals("年度套餐", planLabel("yearly"))
        assertEquals("7 天订阅", planLabel("trial"))
    }

    @Test
    fun deliveryPicksNewestEligibleUrlOnly() {
        val body = """
            {"items":[
              {"id":"old","status":"delivered","plan":"monthly_basic",
               "validUntil":"2027-06-01T00:00:00Z",
               "subscriptionUrl":"https://sub.flinkvpn.com/old.yaml",
               "updatedAt":"2026-12-01T00:00:00Z"},
              {"id":"revoked","status":"revoked","plan":"monthly_basic",
               "validUntil":"2028-01-01T00:00:00Z",
               "subscriptionUrl":"https://sub.flinkvpn.com/revoked.yaml"},
              {"id":"new","status":"issued","plan":"monthly_basic",
               "validUntil":"2027-01-01T00:00:00Z",
               "subscriptionUrl":"https://sub.flinkvpn.com/new.yaml",
               "updatedAt":"2026-12-10T00:00:00Z"},
              {"id":"expired","status":"delivered","plan":"yearly",
               "validUntil":"2026-01-01T00:00:00Z",
               "subscriptionUrl":"https://sub.flinkvpn.com/expired.yaml"}
            ]}
        """.trimIndent()
        // Newest validUntil among eligible wins (old, 2027-06).
        val delivery = parseSubscriptionDelivery(body, now)
        assertEquals("https://sub.flinkvpn.com/old.yaml", delivery.subscriptionUrl)
        assertEquals("monthly_basic", delivery.generatePlanId)
        val empty = parseSubscriptionDelivery("""{"items":[]}""", now)
        assertNull(empty.subscriptionUrl)
        assertNull(empty.generatePlanId)
    }

    @Test
    fun clashNodesBlockAndFlowStyles() {
        val yaml = """
            mixed-port: 7890
            proxies:
              - name: "日本东京 01"
                type: vless
                server: jp1.example.com
                port: 443
                uuid: 00000000-0000-0000-0000-000000000000
              - {name: 新加坡 01, type: hysteria2, server: sg1.example.com, port: 8443, password: x}
              - name: "剩余流量：80 GB"
                type: vless
                server: info.example.com
                port: 443
              - name: 旧协议节点
                type: trojan
                server: old.example.com
                port: 443
            proxy-groups:
              - name: PROXY
                type: select
        """.trimIndent()
        val nodes = parseClashNodes(yaml)
        assertEquals(4, nodes.size)
        assertEquals("日本东京 01", nodes[0].name)
        assertTrue(nodes[0].selectable)
        assertEquals("新加坡 01", nodes[1].name)
        assertEquals("hysteria2", nodes[1].protocol)
        assertTrue(nodes[2].info)
        assertFalse(nodes[2].selectable)
        assertFalse(nodes[3].supported)
        assertFalse(nodes[3].selectable)
        // Stable identity across reordering (selection memory).
        val reordered = parseClashNodes(
            yaml.replace("日本东京 01", "日本东京 01"),
        )
        assertEquals(nodes[0].id, reordered[0].id)
        // No proxies -> empty, never examples.
        assertTrue(parseClashNodes("mixed-port: 7890\n").isEmpty())
        assertTrue(parseSubscriptionNodes("garbage").isEmpty())
    }

    @Test
    fun uriListNodesUseFragmentNames() {
        val text = "vless://uuid@jp.example.com:443?security=tls#" +
            "%E6%97%A5%E6%9C%AC%2001\n" +
            "trojan://pw@old.example.com:443#Old\n"
        val nodes = parseUriListNodes(text)
        assertEquals(2, nodes.size)
        assertEquals("日本 01", nodes[0].name)
        assertTrue(nodes[0].selectable)
        assertFalse(nodes[1].supported)
    }

    @Test
    fun clashEndpointsAreRetainedForLatencyProbeOnly() {
        val yaml = """
            proxies:
              - name: 日本 01
                type: vless
                server: jp1.example.com
                port: 443
                uuid: secret-uuid
              - {name: 新加坡 01, type: hysteria2, server: sg1.example.com, port: 8443, password: x}
              - name: 无端口 01
                type: ss
                server: np.example.com
              - name: 坏端口 01
                type: ss
                server: bp.example.com
                port: 99999
        """.trimIndent()
        val parsed = parseSubscriptionNodesWithEndpoints(yaml)
        assertEquals(4, parsed.nodes.size)
        val jp = parsed.endpointsByNodeId[parsed.nodes[0].id]!!
        assertEquals("vless", jp.protocol)
        assertEquals("jp1.example.com", jp.server)
        assertEquals(443, jp.port)
        val sg = parsed.endpointsByNodeId[parsed.nodes[1].id]!!
        assertEquals(8443, sg.port)
        // Missing/invalid port: no endpoint, never a guessed one.
        assertFalse(parsed.nodes[2].id in parsed.endpointsByNodeId)
        assertFalse(parsed.nodes[3].id in parsed.endpointsByNodeId)
        // Endpoint identity never leaks into logs via toString.
        assertFalse(jp.toString().contains("jp1.example.com"))
    }

    @Test
    fun uriEndpointsParseHostPortAndIpv6() {
        val text = "vless://uuid@jp.example.com:443?security=tls#JP\n" +
            "ss://pw@[2001:db8::1]:8388#V6\n" +
            "vless://uuid@noport.example.com#NP\n"
        val parsed = parseSubscriptionNodesWithEndpoints(text)
        assertEquals(3, parsed.nodes.size)
        assertEquals(
            443,
            parsed.endpointsByNodeId[parsed.nodes[0].id]?.port,
        )
        val v6 = parsed.endpointsByNodeId[parsed.nodes[1].id]!!
        assertEquals("2001:db8::1", v6.server)
        assertEquals(8388, v6.port)
        assertFalse(parsed.nodes[2].id in parsed.endpointsByNodeId)
    }

    @Test
    fun reconcileReportsVanishedSelection() {
        val a = NodeItem("node-a", "A", "vless", supported = true, info = false)
        val b = NodeItem("node-b", "B", "ss", supported = true, info = false)
        val prefs = NodePrefs(
            accountId = "acc",
            selectedNodeId = "node-gone",
            selectedNodeName = "已下线节点",
            favoriteIds = listOf("node-a", "node-gone"),
            recentIds = listOf("node-gone", "node-b"),
        )
        val result = reconcileNodePrefs(prefs, listOf(b, a))
        assertTrue(result.selectionVanished)
        assertEquals("已下线节点", result.vanishedNodeName)
        // Falls back to vless first; favourites/recents pruned.
        assertEquals("node-a", result.prefs.selectedNodeId)
        assertEquals(listOf("node-a"), result.prefs.favoriteIds)
        assertEquals(listOf("node-b"), result.prefs.recentIds)
        // Kept selection is not vanished.
        val kept = reconcileNodePrefs(
            prefs.copy(selectedNodeId = "node-b", selectedNodeName = "B"),
            listOf(a, b),
        )
        assertFalse(kept.selectionVanished)
        assertEquals("node-b", kept.prefs.selectedNodeId)
        // No selectable nodes -> no selection invented.
        val none = reconcileNodePrefs(prefs, emptyList())
        assertNull(none.prefs.selectedNodeId)
    }

    @Test
    fun searchFiltersByNameAndProtocol() {
        val nodes = listOf(
            NodeItem("1", "日本东京", "vless", true, false),
            NodeItem("2", "Singapore", "hysteria2", true, false),
        )
        assertEquals(1, filterNodes(nodes, "日本").size)
        assertEquals(1, filterNodes(nodes, "HYSTERIA").size)
        assertEquals(2, filterNodes(nodes, " ").size)
        assertEquals(0, filterNodes(nodes, "不存在").size)
    }

    @Test
    fun storedSessionRoundTripHasNoPassword() {
        val session = StoredSession(
            email = "yi@example.com",
            accountId = "acc-1",
            refreshToken = "refresh-secret-value",
            savedAtEpochMs = 123L,
            rememberMe = true,
        )
        val encoded = session.encode()
        assertFalse(encoded.contains("password", ignoreCase = true))
        val decoded = StoredSession.decode(encoded)!!
        assertEquals("yi@example.com", decoded.email)
        assertEquals("acc-1", decoded.accountId)
        // toString never leaks the token.
        assertFalse(session.toString().contains("refresh-secret-value"))
        assertNull(StoredSession.decode("{}"))
        assertNull(StoredSession.decode("junk"))
        // Default kind is cognito and persists as v2.
        assertEquals(AuthKind.COGNITO, decoded.authKind)
        assertTrue(encoded.contains("\"v\":2"))
        assertTrue(encoded.contains("\"authKind\":\"cognito\""))
    }

    @Test
    fun storedSessionAuthKindV1CompatAndWebRoundTrip() {
        // v1 record (pre-web-login): decodes as cognito.
        val v1 = "{\"v\":1,\"email\":\"yi@example.com\"," +
            "\"accountId\":\"acc-1\",\"refreshToken\":\"r1\"," +
            "\"savedAtEpochMs\":123,\"rememberMe\":true}"
        assertEquals(AuthKind.COGNITO, StoredSession.decode(v1)!!.authKind)
        // Web session round-trips its kind.
        val web = StoredSession(
            email = "yi@example.com",
            accountId = "acc-1",
            refreshToken = "fldtr_" + "a".repeat(43),
            savedAtEpochMs = 456L,
            rememberMe = true,
            authKind = AuthKind.WEB,
        )
        val decodedWeb = StoredSession.decode(web.encode())!!
        assertEquals(AuthKind.WEB, decodedWeb.authKind)
        assertEquals(web.refreshToken, decodedWeb.refreshToken)
        // Unknown kind / future version fail closed, never guess
        // which endpoint a refresh token belongs to.
        assertNull(
            StoredSession.decode(
                web.encode().replace("\"web\"", "\"other\""),
            ),
        )
        assertNull(
            StoredSession.decode(
                web.encode().replace("\"v\":2", "\"v\":3"),
            ),
        )
    }

    @Test
    fun nodePrefsRoundTripAndRecents() {
        val node = NodeItem("n1", "节点一", "vless", true, false)
        var prefs = NodePrefs(accountId = "acc").withSelection(node)
        prefs = prefs.withFavoriteToggled("n1")
        val decoded = NodePrefs.decode(prefs.encode())!!
        assertEquals("n1", decoded.selectedNodeId)
        assertEquals(listOf("n1"), decoded.favoriteIds)
        assertEquals(listOf("n1"), decoded.recentIds)
        assertTrue(decoded.withFavoriteToggled("n1").favoriteIds.isEmpty())
    }

    @Test
    fun redactionAndFormatting() {
        val log = "Authorization: Bearer abc.def.ghi password=hunter2 " +
            "\"refreshToken\":\"tok123\" url https://sub.flinkvpn.com/x?k=secret"
        val redacted = redactForLog(log, listOf("secret"))
        assertFalse(redacted.contains("abc.def.ghi"))
        assertFalse(redacted.contains("hunter2"))
        assertFalse(redacted.contains("tok123"))
        assertFalse(redacted.contains("secret"))
        assertEquals("y***@example.com", maskEmail("yi@example.com"))
        assertEquals("暂无数据", formatBytes(null))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("100 GB", formatBytes(107374182400L))
    }

    @Test
    fun iso8601AndDateFormatting() {
        assertEquals(0L, parseIso8601ToEpochMs("1970-01-01T00:00:00Z"))
        assertEquals(
            parseIso8601ToEpochMs("2026-12-19T08:00:00+08:00"),
            parseIso8601ToEpochMs("2026-12-19T00:00:00.000Z"),
        )
        assertNull(parseIso8601ToEpochMs("2026-13-01T00:00:00Z"))
        assertNull(parseIso8601ToEpochMs("tomorrow"))
        assertEquals("2026-12-19", formatDateUtc(now))
        assertEquals("—", formatDateUtc(null))
    }

    @Test
    fun portalDestinationsAreDeepLinks() {
        assertTrue(
            PortalDestination.PURCHASE_OR_RENEW.url
                .endsWith("#portal=marketplace"),
        )
        assertTrue(PortalDestination.RECHARGE.url.endsWith("#portal=wallet"))
        assertTrue(PortalDestination.ORDERS.url.endsWith("#portal=orders"))
        assertTrue(PortalDestination.GIFT_CARD.url.endsWith("#portal=redeem"))
        assertTrue(
            PortalDestination.REFERRAL.url.endsWith("#portal=referrals"),
        )
        assertTrue(
            PortalDestination.REGISTER.url.endsWith("/web/register/"),
        )
        // Eight concept entries (2026-12-22): user-center home and
        // manage-plan land on the dashboard （概览: current plan +
        // traffic), account security on the merged profile page.
        // No destination may carry a credential or subscription link.
        assertTrue(
            PortalDestination.USER_CENTER.url.endsWith("#portal=dashboard"),
        )
        assertTrue(
            PortalDestination.MANAGE_PLAN.url.endsWith("#portal=dashboard"),
        )
        assertTrue(
            PortalDestination.ACCOUNT_SECURITY.url
                .endsWith("#portal=profile"),
        )
        for (destination in PortalDestination.entries) {
            assertTrue("token" !in destination.url.lowercase())
            assertTrue("code=" !in destination.url)
            assertTrue(destination.url.startsWith("https://web.flinkvpn.com"))
        }
    }
}

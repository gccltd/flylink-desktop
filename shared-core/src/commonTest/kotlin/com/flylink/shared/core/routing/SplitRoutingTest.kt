package com.flylink.shared.core.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SplitModeTest {
    @Test
    fun wireRoundTripAndLegacyDefault() {
        assertEquals(SplitMode.GLOBAL, SplitMode.fromWire("global"))
        assertEquals(SplitMode.RULE, SplitMode.fromWire(" Rule "))
        assertEquals(SplitMode.AUTO, SplitMode.fromWire("auto"))
        // The only mode shipped before split routing reads as auto.
        assertEquals(SplitMode.AUTO, SplitMode.fromWire("default"))
        assertNull(SplitMode.fromWire("banana"))
        assertNull(SplitMode.fromWire(null))
    }

    @Test
    fun defaultsAreAutoWithProxyFallback() {
        val s = SplitSettings.default()
        assertEquals(SplitMode.AUTO, s.mode)
        assertEquals(RuleAction.PROXY, s.fallbackAction)
        assertTrue(validateSplitSettings(s).isEmpty(), validateSplitSettings(s).toString())
    }
}

class AutoModeDecisionTest {
    private val settings = SplitSettings.default()

    private fun decide(host: String? = null, ip: String? = null, process: String? = null) =
        decideRoute(settings, TrafficProbe(host = host, ip = ip, processName = process))

    @Test
    fun domesticDirectForeignProxy() {
        assertEquals(RuleAction.DIRECT, decide(host = "www.baidu.com").action)
        assertEquals(RuleAction.DIRECT, decide(host = "mp.weixin.qq.com").action)
        assertEquals(RuleAction.DIRECT, decide(host = "www.alipay.com").action)
        assertEquals(RuleAction.DIRECT, decide(host = "item.taobao.com").action)
        assertEquals(RuleAction.DIRECT, decide(host = "news.example.cn").action)
        assertEquals(RuleAction.DIRECT, decide(host = "example.cn").action)
        assertEquals(RuleAction.PROXY, decide(host = "www.google.com").action)
        assertEquals(RuleAction.PROXY, decide(host = "www.youtube.com").action)
        assertEquals(RuleAction.PROXY, decide(host = "chatgpt.com").action)
        assertEquals(RuleAction.PROXY, decide(host = "unknown.example.org").action)
    }

    @Test
    fun suffixMatchRespectsLabelBoundary() {
        // notbaidu.com must not match the baidu.com suffix rule.
        val d = decide(host = "notbaidu.com")
        assertEquals(RuleAction.PROXY, d.action)
        assertEquals("fallback", d.matchedRuleId)
    }

    @Test
    fun lanAndPrivateAlwaysDirect() {
        assertEquals(RuleAction.DIRECT, decide(ip = "192.168.1.20").action)
        assertEquals(RuleAction.DIRECT, decide(ip = "10.0.0.5").action)
        assertEquals(RuleAction.DIRECT, decide(ip = "172.19.0.1").action) // TUN gateway range
        assertEquals(RuleAction.DIRECT, decide(ip = "100.64.0.9").action) // tailnet CGNAT
        assertEquals(RuleAction.DIRECT, decide(ip = "fe80::1").action)
        assertEquals(RuleAction.DIRECT, decide(host = "192.168.0.1").action)
        assertEquals(RuleAction.PROXY, decide(ip = "203.0.113.7").action)
    }

    @Test
    fun userOverrideBeatsDomesticBuiltinButNotLan() {
        val s = settings.copy(
            rules = listOf(
                SplitRule("force-proxy-baidu", "百度走节点", RuleMatchType.DOMAIN_SUFFIX, "baidu.com", RuleAction.PROXY),
                SplitRule("force-proxy-lan", "局域网走节点", RuleMatchType.IP_CIDR, "192.168.0.0/16", RuleAction.PROXY),
            ),
        )
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(host = "www.baidu.com")).action)
        // LAN safety layer sits ahead of user overrides in auto mode.
        assertEquals(RuleAction.DIRECT, decideRoute(s, TrafficProbe(ip = "192.168.1.2")).action)
    }

    @Test
    fun disabledUserRuleDoesNotFire() {
        val s = settings.copy(
            rules = listOf(
                SplitRule("off", "关", RuleMatchType.DOMAIN_SUFFIX, "google.com", RuleAction.DIRECT, enabled = false),
            ),
        )
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(host = "www.google.com")).action)
    }
}

class GlobalAndRuleModeTest {
    @Test
    fun globalSendsEverythingThroughNode() {
        val s = SplitSettings(mode = SplitMode.GLOBAL)
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(host = "www.baidu.com")).action)
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(ip = "192.168.1.1")).action)
        val p = projectToMihomo(s)
        assertEquals(listOf("MATCH,PROXY"), p.rules)
        // Never Mihomo's native global mode (GLOBAL selector can sit on DIRECT).
        assertTrue(p.yamlFragment.startsWith("mode: rule\n"), p.yamlFragment)
    }

    @Test
    fun ruleModeRespectsListExactly() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("only-google", "Google", RuleMatchType.DOMAIN_SUFFIX, "google.com", RuleAction.PROXY),
            ),
            fallbackAction = RuleAction.DIRECT,
        )
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(host = "www.google.com")).action)
        // No built-ins leak into rule mode: baidu and LAN take the fallback.
        assertEquals(RuleAction.DIRECT, decideRoute(s, TrafficProbe(host = "www.baidu.com")).action)
        assertEquals(RuleAction.DIRECT, decideRoute(s, TrafficProbe(ip = "192.168.1.1")).action)
        assertEquals(
            listOf("DOMAIN-SUFFIX,google.com,PROXY", "MATCH,DIRECT"),
            projectToMihomo(s).rules,
        )
    }

    @Test
    fun ruleModeFirstMatchWins() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("exact", "精确", RuleMatchType.DOMAIN, "www.google.com", RuleAction.DIRECT),
                SplitRule("suffix", "后缀", RuleMatchType.DOMAIN_SUFFIX, "google.com", RuleAction.PROXY),
            ),
        )
        assertEquals("exact", decideRoute(s, TrafficProbe(host = "www.google.com")).matchedRuleId)
        assertEquals("suffix", decideRoute(s, TrafficProbe(host = "mail.google.com")).matchedRuleId)
    }

    @Test
    fun keywordAndProcessRules() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("kw", "关键词", RuleMatchType.DOMAIN_KEYWORD, "video", RuleAction.PROXY),
                SplitRule("wechat", "微信", RuleMatchType.PROCESS_NAME, "WeChat.exe", RuleAction.DIRECT),
            ),
        )
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(host = "cdn.video.example.com")).action)
        assertEquals(RuleAction.DIRECT, decideRoute(s, TrafficProbe(processName = "wechat.exe")).action)
        val p = projectToMihomo(s)
        assertTrue(p.requiresProcessLookup)
        assertTrue("find-process-mode: always" in p.yamlFragment)
        assertTrue("PROCESS-NAME,WeChat.exe,DIRECT" in p.rules)
    }
}

class MihomoProjectionTest {
    @Test
    fun autoProjectionShape() {
        val p = projectToMihomo(SplitSettings.default())
        assertEquals("MATCH,PROXY", p.rules.last())
        assertTrue("DOMAIN-SUFFIX,cn,DIRECT" in p.rules)
        assertTrue("DOMAIN-SUFFIX,qq.com,DIRECT" in p.rules)
        assertTrue("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve" in p.rules)
        assertTrue("IP-CIDR6,fe80::/10,DIRECT,no-resolve" in p.rules)
        assertFalse(p.geoDataRequired)
        assertTrue(p.rules.none { it.startsWith("GEOIP") || it.startsWith("GEOSITE") })
        // User list duplicates of built-ins collapse to one line.
        assertEquals(1, p.rules.count { it == "DOMAIN-SUFFIX,baidu.com,DIRECT" })
        assertTrue(p.yamlFragment.contains("  - \"MATCH,PROXY\"\n"))
    }

    @Test
    fun coveredSuffixRulesAreSlimmedFromProjection() {
        // v0.1.13 engine rule slimming: rules already covered by
        // an earlier same-action DOMAIN-SUFFIX never reach the
        // engine; a different-action override stays in order.
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("a", "QQ", RuleMatchType.DOMAIN_SUFFIX, "qq.com", RuleAction.DIRECT),
                SplitRule("b", "mail", RuleMatchType.DOMAIN, "mail.qq.com", RuleAction.DIRECT),
                SplitRule("c", "wx", RuleMatchType.DOMAIN_SUFFIX, "wx.qq.com", RuleAction.DIRECT),
                SplitRule("d", "override", RuleMatchType.DOMAIN, "vip.qq.com", RuleAction.PROXY),
                SplitRule("e", "other", RuleMatchType.DOMAIN_SUFFIX, "example.com", RuleAction.PROXY),
            ),
        )
        assertEquals(
            listOf(
                "DOMAIN-SUFFIX,qq.com,DIRECT",
                "DOMAIN,vip.qq.com,PROXY",
                "DOMAIN-SUFFIX,example.com,PROXY",
                "MATCH,PROXY",
            ),
            projectToMihomo(s).rules,
        )
        // Default AUTO projection stays lean and MATCH-terminated.
        val auto = projectToMihomo(SplitSettings.default())
        assertEquals("MATCH,PROXY", auto.rules.last())
        assertTrue(auto.rules.size <= 44, "auto rules=${auto.rules.size}")
    }

    @Test
    fun geoRulesRefusedUntilDataStaged() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("geoip-cn", "国内 IP", RuleMatchType.GEOIP, "CN", RuleAction.DIRECT),
            ),
        )
        val e = assertFailsWith<SplitRoutingException> { projectToMihomo(s) }
        assertEquals("GEO_DATA_UNAVAILABLE", e.issues.single().code)
        val p = projectToMihomo(s, ProjectionOptions(geoDataAvailable = true))
        assertEquals(listOf("GEOIP,CN,DIRECT,no-resolve", "MATCH,PROXY"), p.rules)
        assertTrue(p.geoDataRequired)
    }

    @Test
    fun autoAddsGeoRulesWhenDataStaged() {
        val p = projectToMihomo(
            SplitSettings.default(),
            ProjectionOptions(geoDataAvailable = true),
        )
        assertTrue("GEOSITE,cn,DIRECT" in p.rules)
        assertTrue("GEOIP,CN,DIRECT,no-resolve" in p.rules)
        // Geo sits ahead of the fallback, behind explicit suffix rules.
        assertTrue(p.rules.indexOf("GEOIP,CN,DIRECT,no-resolve") < p.rules.lastIndex)
    }

    @Test
    fun customProxyTargetAndTargetValidation() {
        val s = SplitSettings(mode = SplitMode.GLOBAL)
        assertEquals(
            listOf("MATCH,Node-A"),
            projectToMihomo(s, ProjectionOptions(proxyTarget = "Node-A")).rules,
        )
        for (bad in listOf("DIRECT", "GLOBAL", "has space", "a,b", "")) {
            assertFailsWith<SplitRoutingException> {
                projectToMihomo(s, ProjectionOptions(proxyTarget = bad))
            }
        }
    }

    @Test
    fun geoDecisionUsesInjectedLookup() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("geoip-cn", "国内 IP", RuleMatchType.GEOIP, "CN", RuleAction.DIRECT),
            ),
        )
        val cn = decideRoute(s, TrafficProbe(ip = "203.0.113.7")) { _, _ -> true }
        assertEquals(RuleAction.DIRECT, cn.action)
        val unknown = decideRoute(s, TrafficProbe(ip = "203.0.113.7"))
        assertEquals(RuleAction.PROXY, unknown.action) // no data -> no match -> fallback
    }
}

class RuleValidationTest {
    private fun issuesFor(rule: SplitRule): List<RuleIssue> =
        validateSplitSettings(SplitSettings(mode = SplitMode.RULE, rules = listOf(rule)))

    @Test
    fun normalizationCanonicalizesValues() {
        val s = normalizeSplitSettings(
            SplitSettings(
                rules = listOf(
                    SplitRule("a", "A", RuleMatchType.DOMAIN_SUFFIX, " *.Baidu.COM. ", RuleAction.DIRECT),
                    SplitRule("b", "B", RuleMatchType.IP_CIDR, "192.168.1.20/16", RuleAction.DIRECT),
                    SplitRule("c", "C", RuleMatchType.IP_CIDR, "FE80:0000:0000:0000:0000:0000:0000:0001/10", RuleAction.DIRECT),
                    SplitRule("d", "D", RuleMatchType.GEOIP, "cn", RuleAction.DIRECT),
                ),
            ),
        )
        assertEquals(listOf("baidu.com", "192.168.0.0/16", "fe80::/10", "CN"), s.rules.map { it.value })
    }

    @Test
    fun rejectsInjectionAndMalformedValues() {
        val cases = listOf(
            SplitRule("x", "X", RuleMatchType.DOMAIN_SUFFIX, "a.com,DIRECT", RuleAction.PROXY),
            SplitRule("x", "X", RuleMatchType.DOMAIN_SUFFIX, "a.com\"\n- MATCH,DIRECT", RuleAction.PROXY),
            SplitRule("x", "X", RuleMatchType.DOMAIN_SUFFIX, "-bad-.com", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.DOMAIN, "nodot", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.DOMAIN_SUFFIX, "192.168.0.1", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.IP_CIDR, "192.168.0.0/33", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.IP_CIDR, "999.1.1.0/24", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.IP_CIDR, "192.168.0.0", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.IP_CIDR, "2001:db8::/129", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.GEOIP, "CHN", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.PROCESS_NAME, "C:\\Apps\\WeChat.exe", RuleAction.DIRECT),
            SplitRule("x", "X", RuleMatchType.DOMAIN_KEYWORD, "two words", RuleAction.PROXY),
            SplitRule("Bad Id", "X", RuleMatchType.DOMAIN_SUFFIX, "a.com", RuleAction.DIRECT),
        )
        for (rule in cases) {
            assertTrue(issuesFor(rule).isNotEmpty(), "expected issues for $rule")
        }
    }

    @Test
    fun duplicateEnabledMatchFlaggedDisabledIgnored() {
        val dup = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("a", "A", RuleMatchType.DOMAIN_SUFFIX, "a.com", RuleAction.DIRECT),
                SplitRule("b", "B", RuleMatchType.DOMAIN_SUFFIX, "A.com", RuleAction.PROXY),
            ),
        )
        assertEquals("RULE_DUPLICATE", validateSplitSettings(dup).single().code)
        val disabledDup = dup.copy(
            rules = listOf(dup.rules[0], dup.rules[1].copy(enabled = false)),
        )
        assertTrue(validateSplitSettings(disabledDup).isEmpty())
    }

    @Test
    fun brokenDisabledRuleDoesNotBlockProjection() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("bad", "坏", RuleMatchType.IP_CIDR, "not-a-cidr", RuleAction.DIRECT, enabled = false),
                SplitRule("ok", "好", RuleMatchType.DOMAIN_SUFFIX, "google.com", RuleAction.PROXY),
            ),
        )
        assertTrue(validateSplitSettings(s).isNotEmpty())
        assertEquals(
            listOf("DOMAIN-SUFFIX,google.com,PROXY", "MATCH,PROXY"),
            projectToMihomo(s).rules,
        )
    }

    @Test
    fun ipv6CidrMatching() {
        val s = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("v6", "V6", RuleMatchType.IP_CIDR, "2001:db8::/32", RuleAction.DIRECT),
            ),
        )
        assertEquals(RuleAction.DIRECT, decideRoute(s, TrafficProbe(ip = "2001:db8:1::1")).action)
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(ip = "2001:db9::1")).action)
        assertEquals(RuleAction.PROXY, decideRoute(s, TrafficProbe(ip = "192.0.2.1")).action)
    }
}

class SplitSettingsCodecTest {
    @Test
    fun roundTripPreservesSettings() {
        val original = SplitSettings(
            mode = SplitMode.RULE,
            rules = listOf(
                SplitRule("a", "百度", RuleMatchType.DOMAIN_SUFFIX, "baidu.com", RuleAction.DIRECT),
                SplitRule("b", "微信", RuleMatchType.PROCESS_NAME, "WeChat.exe", RuleAction.DIRECT, enabled = false),
            ),
            fallbackAction = RuleAction.DIRECT,
        )
        val decoded = SplitSettingsCodec.decode(SplitSettingsCodec.encode(original))
        assertEquals(original, decoded)
        val defaults = SplitSettings.default()
        assertEquals(defaults, SplitSettingsCodec.decode(SplitSettingsCodec.encode(defaults)))
    }

    @Test
    fun decodeRejectsBadInput() {
        for (bad in listOf(
            "not json",
            """{"version":2,"mode":"auto","fallback":"proxy","rules":[]}""",
            """{"version":1,"mode":"banana","fallback":"proxy","rules":[]}""",
            """{"version":1,"mode":"auto","fallback":"proxy","rules":[{"id":"a","label":"A","type":"nope","value":"a.com","action":"direct"}]}""",
            """{"version":1,"mode":"auto","fallback":"proxy","rules":[{"id":"a","label":"A","type":"ip-cidr","value":"junk","action":"direct"}]}""",
        )) {
            assertFailsWith<SplitRoutingException> { SplitSettingsCodec.decode(bad) }
        }
    }
}

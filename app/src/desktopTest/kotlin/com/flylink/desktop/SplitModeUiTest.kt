package com.flylink.desktop

import com.flylink.shared.core.routing.RuleAction
import com.flylink.shared.core.routing.RuleMatchType
import com.flylink.shared.core.routing.SplitMode
import com.flylink.shared.core.routing.SplitRule
import com.flylink.shared.core.routing.SplitSettings
import com.flylink.shared.core.routing.projectToMihomo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Node-page split section logic: auto is the default, the rule
 * list groups the atomic engine rules into the concept rows, and
 * group switches flip exactly their rules (GeoIP stays off until
 * geo data is staged). Projection itself is the PR #23 engine's.
 */
class SplitModeUiTest {

    @Test
    fun defaultSettingsAreAutoSplit() {
        assertEquals(SplitMode.AUTO, UiSettings().split.mode)
        assertEquals(SplitMode.AUTO, SplitSettings.default().mode)
        assertEquals(RuleAction.PROXY, SplitSettings.default().fallbackAction)
    }

    @Test
    fun ruleGroupsFollowConceptRows() {
        val groups = splitRuleGroups(SplitSettings.default())
        assertEquals(
            listOf("domestic", "proxy-services", "lan", "geoip-cn"),
            groups.map { it.id },
        )
        val byId = groups.associateBy { it.id }
        assertEquals(RuleAction.DIRECT, byId.getValue("domestic").action)
        assertTrue(byId.getValue("domestic").enabled)
        assertTrue(byId.getValue("domestic").ruleIds.size >= 20)
        assertEquals(RuleAction.PROXY, byId.getValue("proxy-services").action)
        assertEquals(4, byId.getValue("proxy-services").ruleIds.size)
        assertEquals(RuleAction.DIRECT, byId.getValue("lan").action)
        assertFalse(byId.getValue("geoip-cn").enabled)
        assertFalse(byId.getValue("geoip-cn").canTurnOn)
        // Every atomic rule is in exactly one group.
        val grouped = groups.flatMap { it.ruleIds }
        assertEquals(SplitSettings.default().rules.map { it.id }.toSet(), grouped.toSet())
        assertEquals(grouped.size, grouped.toSet().size)
    }

    @Test
    fun togglingGroupFlipsOnlyItsRules() {
        val base = SplitSettings.default().copy(mode = SplitMode.RULE)
        val off = withSplitRuleGroupEnabled(base, "domestic", false)
        assertTrue(
            off.rules.filter { it.id.startsWith("builtin-cn-") }
                .none { it.enabled },
        )
        assertTrue(
            off.rules.filter { it.id.startsWith("proxy-") }.all { it.enabled },
        )
        val backOn = withSplitRuleGroupEnabled(off, "domestic", true)
        assertEquals(base.rules, backOn.rules)
        // Unknown group is a no-op, never a guess.
        assertEquals(base, withSplitRuleGroupEnabled(base, "nope", false))
    }

    @Test
    fun geoipGroupCannotBeTurnedOn() {
        val base = SplitSettings.default().copy(mode = SplitMode.RULE)
        val tried = withSplitRuleGroupEnabled(base, "geoip-cn", true)
        assertFalse(tried.rules.single { it.id == "geoip-cn" }.enabled)
        // Turning it off from a persisted enabled state stays allowed.
        val enabled = base.copy(
            rules = base.rules.map {
                if (it.id == "geoip-cn") it.copy(enabled = true) else it
            },
        )
        val off = withSplitRuleGroupEnabled(enabled, "geoip-cn", false)
        assertFalse(off.rules.single { it.id == "geoip-cn" }.enabled)
    }

    @Test
    fun customRulesFormTheirOwnGroup() {
        val custom = SplitRule(
            id = "my-bank", label = "银行", type = RuleMatchType.DOMAIN_SUFFIX,
            value = "bank.example", action = RuleAction.DIRECT,
        )
        val settings = SplitSettings.default()
            .copy(rules = SplitSettings.default().rules + custom)
        val group = splitRuleGroups(settings).last()
        assertEquals("custom", group.id)
        assertEquals(listOf("my-bank"), group.ruleIds)
    }

    @Test
    fun modeDescriptionsMatchConceptAndPolicy() {
        assertEquals(
            "全部流量走所选节点", splitModeDescription(SplitMode.GLOBAL).first,
        )
        assertEquals(
            "按已启用的规则分流", splitModeDescription(SplitMode.RULE).first,
        )
        assertEquals(
            "国内直连，国外走所选节点",
            splitModeDescription(SplitMode.AUTO).first,
        )
        // Every mode has an English line too (bilingual UI).
        for (mode in SplitMode.values()) {
            assertTrue(splitModeDescription(mode).second.isNotBlank())
        }
    }

    @Test
    fun ruleDrawerWidthFollowsConceptClamp() {
        // ~37% of the window, clamped to 380..560dp.
        assertEquals(414, ruleDrawerWidthDp(1120))
        assertEquals(560, ruleDrawerWidthDp(1536))
        assertEquals(474, ruleDrawerWidthDp(1280))
        assertEquals(380, ruleDrawerWidthDp(960))
        // Narrow windows shrink the drawer, keeping a scrim strip.
        assertEquals(352, ruleDrawerWidthDp(400))
        assertTrue(ruleDrawerWidthDp(320) < 320)
    }

    @Test
    fun eachModeProjectsThroughTheEngine() {
        val global = projectToMihomo(
            SplitSettings.default().copy(mode = SplitMode.GLOBAL),
        )
        assertEquals(listOf("MATCH,PROXY"), global.rules)
        val auto = projectToMihomo(SplitSettings.default())
        assertEquals("MATCH,PROXY", auto.rules.last())
        assertTrue(auto.rules.any { it.startsWith("DOMAIN-SUFFIX,cn,DIRECT") })
        val rule = projectToMihomo(
            SplitSettings.default().copy(
                mode = SplitMode.RULE,
                fallbackAction = RuleAction.DIRECT,
            ),
        )
        assertEquals("MATCH,DIRECT", rule.rules.last())
    }
}

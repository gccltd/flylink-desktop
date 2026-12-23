package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Concept 01/02 guard (Yi 2026-12-22): home bottom is ONE
 * translucent light-blue float (node 51 / plan 49, radius 40),
 * no standing hint under the power button; account center is a
 * white integrated page (masked email, one solid web-center
 * button, plan bar, six web-service rows; official logos in the title strip) with
 * the old card groups gone. Visual acceptance is the lucky
 * real-machine capture; this pins the source contract.
 */
class HomeAccountConceptTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText()
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText()
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    @Test
    fun homeSingleFloatAndStateHints() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        // Single float, 51/49 split, radius 32 (compressed
        // height, Yi red box 2026-12-22), light-blue fill.
        assertTrue("HomeBottomFloat" in app)
        assertTrue("RoundedCornerShape(32.dp)" in app)
        assertTrue("weight(51f)" in app && "weight(49f)" in app)
        assertTrue("0xFFDCEBFF" in app)
        // State-table hints, no standing generic copy rendered.
        assertTrue("点击电源按钮开始连接" in app)
        assertTrue("请先登录" in app && "请选择节点" in app)
        assertTrue("genericNotes" in app)
        // Manage plan goes to the web, switch node stays in-app.
        assertTrue("PortalDestination.MANAGE_PLAN" in app)
        assertTrue("切换节点" in app)
        // Original gradient logo wordmark above the nav.
        assertTrue("0xFF00A8FF" in app && "LogoWordmark.copy" in app)
    }

    @Test
    fun accountWhiteIntegratedWithEightEntries() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        val sections = source(
            "src/commonMain/kotlin/com/flylink/desktop/AccountSections.kt",
        )
        // White integrated page, masked email. The blue
        // 打开网页版用户中心 button was removed (Yi 2026-12-22);
        // web-service entries + sign-out stay.
        assertTrue("background(FlinkColors.Surface)" in app)
        assertTrue("maskEmail(it)" in sections)
        assertTrue("打开网页版用户中心" !in app)
        assertTrue("Open web user center" !in app)
        assertTrue("WebServicesSection(twoColumns, onOpenPortal)" in app)
        assertTrue("退出登录" in app)
        // Six web services in concept order + browser hint once.
        assertTrue("网页服务" in sections)
        assertTrue("将在默认浏览器中打开" in sections)
        for (label in listOf(
            "购买与续费", "礼品卡", "钱包充值", "邀请好友", "我的订单", "账户安全",
        )) {
            assertTrue(label in sections, "missing web service $label")
        }
        for (destination in listOf(
            "PURCHASE_OR_RENEW", "GIFT_CARD", "RECHARGE", "REFERRAL",
            "ORDERS", "ACCOUNT_SECURITY",
        )) {
            assertTrue(
                "PortalDestination.$destination" in sections,
                "missing destination $destination",
            )
        }
        // Old duplicate groups are gone.
        assertTrue("常用服务" !in app)
        assertTrue("用户中心服务" !in sections)
        assertTrue("ServiceCard" !in app)
        // Official logos moved to the window title strip
        // (Yi 2026-12-22); no capsule row on the account page.
        assertTrue("TitleBarOfficialIcons(onOpenExternal)" in app)
        assertTrue("OfficialCapsules" !in app)
    }

    @Test
    fun remainingFractionAndPercentAreHonest() {
        // Concept example: 94.89 / 200 = 47.445% -> 47.4%.
        val fraction = remainingFraction(9489, 20000, unlimited = false)
        assertEquals(0.47445f, fraction!!, 0.0001f)
        assertEquals("47.4%", remainingPercentLabel(fraction))
        assertEquals("100.0%", remainingPercentLabel(1.5f))
        assertEquals("0.0%", remainingPercentLabel(-0.2f))
        // No honest figure: unlimited / unknown / zero total.
        assertNull(remainingFraction(100, 200, unlimited = true))
        assertNull(remainingFraction(null, 200, unlimited = false))
        assertNull(remainingFraction(100, null, unlimited = false))
        assertNull(remainingFraction(100, 0, unlimited = false))
        // Over-remaining clamps instead of overflowing the bar.
        assertEquals(1f, remainingFraction(300, 200, unlimited = false))
    }
}

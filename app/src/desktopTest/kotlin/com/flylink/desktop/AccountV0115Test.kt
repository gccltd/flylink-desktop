package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * v0.1.15 account-center rebuild (Yi 2026-12-23 concept):
 * blue/white divider hierarchy, no cards; email primary with
 * real sync state/time/button; plan row keeps remaining, total
 * and remaining-percent strictly distinct; six light web-service
 * rows with hover/pressed washes and no shadow; bottom status
 * shows real data only (device limit, never an invented bound
 * count). Engine/protocol/auth/plan maths untouched.
 */
class AccountV0115Test {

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
    fun syncFourStatesFromRealFields() {
        assertEquals(
            AccountSyncState.SYNCING,
            accountSyncState(syncing = true, error = null, lastSyncEpochMs = 1L),
        )
        assertEquals(
            AccountSyncState.FAILED,
            accountSyncState(
                syncing = false, error = "同步失败：网络不可用",
                lastSyncEpochMs = 1L,
            ),
        )
        assertEquals(
            AccountSyncState.FAILED,
            accountSyncState(
                syncing = false, error = "节点同步失败：超时",
                lastSyncEpochMs = null,
            ),
        )
        assertEquals(
            AccountSyncState.SYNCED,
            accountSyncState(syncing = false, error = null, lastSyncEpochMs = 1L),
        )
        assertEquals(
            AccountSyncState.NEVER,
            accountSyncState(syncing = false, error = null, lastSyncEpochMs = null),
        )
        // A non-sync error never masquerades as sync failure.
        assertEquals(
            AccountSyncState.SYNCED,
            accountSyncState(
                syncing = false, error = "无法打开浏览器",
                lastSyncEpochMs = 1L,
            ),
        )
    }

    @Test
    fun syncTimeFormat() {
        // 2026-12-23 14:30 UTC.
        assertEquals("2026-12-23 14:30", formatSyncTimeUtc(1_798_036_200_000L))
    }

    @Test
    fun tokensAndLayoutContract() {
        val sections = source(
            "src/commonMain/kotlin/com/flylink/desktop/AccountSections.kt",
        )
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        // Concept tokens.
        for (hex in listOf(
            "0xFF286CF6", "0xFF72A9FF", "0xFF202938", "0xFF8993A3",
            "0xFFE7ECF3", "0xFF16A779",
        )) {
            assertTrue(hex in sections, "missing token $hex")
        }
        assertTrue("val RadiusSmall = 6.dp" in sections)
        assertTrue("val RadiusRow = 8.dp" in sections)
        // Identity + sync button + bottom status wired in the page.
        assertTrue("AccountIdentitySection(" in app)
        assertTrue("AccountStatusSection(" in app)
        assertTrue("PlanSummarySection(account.subscription, onOpenPortal)" in app)
        assertTrue("管理您的账户信息、套餐和服务" in app)
        // Remaining / total / percent strictly distinct labels.
        assertTrue("剩余可用流量 / 总流量" in sections)
        assertTrue("剩余比例" in sections)
        assertTrue("套餐到期时间" in sections)
        // No invented bound-device count.
        assertFalse("当前已绑定" in sections)
        assertTrue("最多可绑定" in sections)
        // Light rows: hover + pressed washes, no shadow, no cards.
        assertTrue("AccountTokens.HoverBg" in sections)
        assertTrue("AccountTokens.PressedBg" in sections)
        assertFalse("softShadow" in sections)
        assertFalse("ServiceCard" in sections)
    }

    @Test
    fun sixEntriesWithSubtitlesKeepDestinations() {
        val sections = source(
            "src/commonMain/kotlin/com/flylink/desktop/AccountSections.kt",
        )
        for (label in listOf(
            "购买与续费", "礼品卡", "钱包充值", "邀请好友", "我的订单", "账户安全",
            "套餐管理及服务续费", "兑换和管理礼品卡", "账户余额管理",
            "邀请奖励与推广", "查看历史订单和支付记录", "登录和安全设置",
        )) {
            assertTrue(label in sections, "missing $label")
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
    }
}

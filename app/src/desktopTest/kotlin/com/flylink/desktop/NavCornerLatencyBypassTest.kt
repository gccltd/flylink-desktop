package com.flylink.desktop

import com.flylink.desktop.account.DNS_TYPE_A
import com.flylink.desktop.account.InterfaceCandidate
import com.flylink.desktop.account.buildDnsQuery
import com.flylink.desktop.account.isPublicUnicast
import com.flylink.desktop.account.parseDnsAnswers
import com.flylink.desktop.account.selectPhysicalInterface
import java.io.File
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Yi 2026-12-22 round: nav/person selected corners + shadow,
 * wordmark bold, deepened rail/title sky, login input clipping
 * + no logout receipt, account blue button removed, latency
 * probe bypassing TUN/proxy via the physical interface.
 */
class NavCornerLatencyBypassTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText().replace("\r\n", "\n")
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    private val app get() = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")

    @Test
    fun navAndPersonSelectedCornersCompleteWithShadowRoom() {
        assertTrue("internal val FlinkNavCapsuleShape = RoundedCornerShape(26.dp)" in app)
        assertTrue("internal val FlinkPersonCardShape = RoundedCornerShape(16.dp)" in app)
        // One shape drives shadow/clip/border for both.
        assertTrue(".softShadow(FlinkNavCapsuleShape)" in app)
        assertTrue(".clip(FlinkNavCapsuleShape)" in app)
        assertTrue("Modifier.softShadow(FlinkPersonCardShape)" in app)
        assertTrue(".clip(FlinkPersonCardShape)" in app)
        // Shadow room padded around capsule box and person card.
        assertTrue(".padding(horizontal = 4.dp, vertical = 6.dp)" in app)
        // Old top-square person clip is gone.
        assertFalse("topStart = 0.dp, topEnd = 0.dp" in app)
        // Person selected state exists.
        assertTrue("val personSelected = current == Screen.Account" in app)
    }

    @Test
    fun railAndTitleSkyDeepenedWordmarkBold() {
        assertTrue("val NavSkyDeep" in app && "val TitleSkyDeep" in app)
        assertTrue("FlinkColors.NavSkyDeep" in app)
        assertTrue("FlinkColors.TitleSkyDeep" in app)
        assertEquals(900, FlinkType.LogoWordmark.fontWeight?.weight)
        val fonts = source(
            "src/desktopMain/kotlin/com/flylink/desktop/FlinkFontFamily.kt",
        )
        assertTrue("face(900, FontStyle.Italic)" in fonts)
    }

    @Test
    fun loginInputsNotClippedAndNoLogoutReceipt() {
        // Both login fields at Material minimum height.
        assertEquals(
            2,
            Regex("""\.height\(56\.dp\)""").findAll(app).count(),
        )
        assertTrue("isLoginReceiptNotice" in app)
        assertTrue(isLoginReceiptNotice("已退出登录，本机保存的登录状态和节点记录已清除。"))
        assertTrue(isLoginReceiptNotice("订阅链接已清除，本机保存的链接和节点记录已删除。"))
        assertFalse(isLoginReceiptNotice("登录已过期，请重新登录。"))
        val controller = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/AccountController.kt",
        )
        assertFalse("已退出登录，本机保存的登录状态和节点记录已清除" in controller)
        assertFalse("订阅链接已清除，本机保存的链接和节点记录已删除" in controller)
    }

    @Test
    fun accountBlueWebCenterButtonRemovedEntriesKept() {
        assertFalse("打开网页版用户中心" in app)
        assertFalse("Open web user center" in app)
        assertTrue("WebServicesSection(twoColumns, onOpenPortal)" in app)
        assertTrue("退出登录" in app)
    }

    @Test
    fun webServiceRowsCompactRoundedHoverNoGreySquare() {
        val sections = source(
            "src/commonMain/kotlin/com/flylink/desktop/AccountSections.kt",
        )
        assertTrue("FlinkWebServiceRowShape = RoundedCornerShape(14.dp)" in app)
        assertTrue(".height(46.dp)" in sections)
        assertTrue("tileDp = 32" in sections)
        assertTrue("Modifier.softShadow(FlinkWebServiceRowShape)" in sections)
        assertTrue(".clip(FlinkWebServiceRowShape)" in sections)
        assertTrue("indication = null" in sections)
        assertTrue("SelectedBg.copy(alpha = washAlpha)" in sections)
        // Old tall square-ripple row is gone.
        assertFalse(".padding(vertical = 12.dp)" in sections)
    }

    @Test
    fun fontSizeManagementPersistsAndScales() {
        assertEquals(1f, UiFontSize.Standard.scale)
        assertEquals(1.12f, UiFontSize.Large.scale)
        assertEquals(UiFontSize.Standard, UiSettings().fontChoice)
        assertTrue("字体管理" in app)
        assertTrue("baseDensity.fontScale * settings.fontChoice.scale" in app)
        assertTrue("SettingsField.FontSize" in app)
        val dir = java.nio.file.Files.createTempDirectory("flink-font").toFile()
        try {
            val file = File(dir, "settings.properties")
            assertTrue(
                SettingsStore(file).save(UiSettings(fontChoice = UiFontSize.Large)),
            )
            // Restart: a fresh store reads 大字 back.
            assertEquals(UiFontSize.Large, SettingsStore(file).load().fontChoice)
            assertTrue(
                SettingsStore(file).save(UiSettings(fontChoice = UiFontSize.Standard)),
            )
            assertEquals(UiFontSize.Standard, SettingsStore(file).load().fontChoice)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun trayLeftOpensRightQuickPopup() {
        val main = File(
            "src/desktopMain/kotlin/com/flylink/desktop/Main.kt",
        ).readText()
        val tray = File(
            "src/desktopMain/kotlin/com/flylink/desktop/TrayMenu.kt",
        ).readText()
        // Left opens/wakes main, right toggles the quick popup.
        assertTrue("onLeftClick = {" in main)
        assertTrue("onRightClickPopup = { logicalClick" in main)
        assertTrue("TrayPopupContent(" in main)
        assertTrue("windowLostFocus" in main)
        assertTrue("trayPopupWindowLocation(" in main)
        // No menu list any more.
        assertTrue("JPopupMenu" !in tray)
        assertTrue("buildTrayPopupMenu" !in tray)
        assertTrue("MouseEvent.BUTTON3" in tray)
        assertTrue("MouseEvent.BUTTON1" in tray)
        // Popup card: gradient wordmark, true-black status,
        // real node/remaining, open-main/exit.
        val popup = app.substring(app.indexOf("fun TrayPopupContent"))
        assertTrue("LogoRow()" in popup)
        assertTrue("color = FlinkColors.Ink, maxLines = 1" in popup)
        assertTrue("剩余流量" in popup)
        assertTrue("打开主窗口" in popup)
        assertTrue("Color.White" in popup)
    }

    @Test
    fun dropdownHoverInsetRoundedNoGreySquare() {
        val item = app.substring(
            app.indexOf("fun FlinkMenuItem"),
            app.indexOf("private fun FlinkDropdown"),
        )
        assertTrue("DropdownMenuItem(" !in item)
        assertTrue("indication = null" in item)
        assertTrue("collectIsHoveredAsState" in item)
        assertTrue("FlinkColors.SelectedBg" in item)
        assertTrue("FlinkColors.SelectedMenuBg" in item)
        assertTrue("RoundedCornerShape(10.dp)" in item)
        assertTrue("style = FlinkType.RowTitle" in item)
        assertTrue("FlinkColors.Ink" in item)
        // Both menus share the row; outer shape/shadow/same width.
        assertEquals(2, app.split("FlinkMenuItem(").size - 2)
        assertTrue("shape = FlinkMenuShape" in app)
        assertTrue("shadowElevation = FlinkShadow.Elevation" in app)
        assertTrue("Modifier.width(168.dp)" in app)
        assertTrue("Modifier.width(sortTriggerWidth)" in app)
    }

    private fun candidate(
        name: String,
        display: String,
        virtual: Boolean = false,
        addr: String = "192.168.1.20",
        index: Int = 7,
    ) = InterfaceCandidate(
        index = index,
        name = name,
        displayName = display,
        isVirtual = virtual,
        isLoopback = false,
        isUp = true,
        supportsMulticast = true,
        mtu = 1500,
        addresses = listOf(InetAddress.getByName(addr)),
    )

    @Test
    fun physicalSelectionExcludesTunAndVirtual() {
        val picked = selectPhysicalInterface(
            listOf(
                candidate("Meta", "Meta Tunnel", addr = "198.18.0.1", index = 3),
                candidate("Wintun", "Wintun Userspace Tunnel", index = 4),
                candidate("Tailscale", "Tailscale", addr = "100.64.0.2", index = 5),
                candidate("vEthernet", "Hyper-V Virtual Ethernet", virtual = true, index = 6),
                candidate("Wi-Fi", "Wi-Fi", index = 9),
            ),
        )
        assertNotNull(picked)
        assertEquals(9, picked.index)
        // TUN-only machine: honest null, never probe via tunnel.
        assertNull(
            selectPhysicalInterface(
                listOf(candidate("Meta", "Meta Tunnel", addr = "198.18.0.1")),
            ),
        )
    }

    @Test
    fun fakeIpAndNonPublicAnswersRejected() {
        assertFalse(isPublicUnicast(InetAddress.getByName("198.18.1.2")))
        assertFalse(isPublicUnicast(InetAddress.getByName("100.64.1.2")))
        assertFalse(isPublicUnicast(InetAddress.getByName("192.168.1.1")))
        assertFalse(isPublicUnicast(InetAddress.getByName("10.0.0.1")))
        assertTrue(isPublicUnicast(InetAddress.getByName("203.0.114.9")))
        assertTrue(isPublicUnicast(InetAddress.getByName("1.1.1.1")))
    }

    @Test
    fun dnsQueryAndAnswerParsing() {
        val query = buildDnsQuery("node.example.com", DNS_TYPE_A)
        assertNotNull(query)
        // Craft a reply: header + question echo + one A answer
        // with a compression pointer.
        val reply = query.copyOf().toMutableList()
        reply[2] = 0x81.toByte(); reply[3] = 0x80.toByte()
        reply[6] = 0; reply[7] = 1 // ANCOUNT=1
        reply += listOf<Byte>(
            0xC0.toByte(), 0x0C, // name pointer
            0, 1, // type A
            0, 1, // class IN
            0, 0, 0, 60, // TTL
            0, 4, // RDLENGTH
            203.toByte(), 0, 114, 9,
        )
        val answers = parseDnsAnswers(reply.toByteArray(), DNS_TYPE_A)
        assertEquals(1, answers.size)
        assertEquals("203.0.114.9", answers[0].hostAddress)
        assertNull(buildDnsQuery("bad..name", DNS_TYPE_A))
    }

    @Test
    fun latencyProbeBindsPhysicalInterfaceSource() {
        val probe = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/NodeLatencyProbe.kt",
        )
        val direct = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/PhysicalDirectProbe.kt",
        )
        assertTrue("PhysicalDirect.resolveDirect" in probe)
        assertTrue("PhysicalDirect.tcp" in probe)
        assertTrue("PhysicalDirect.udpExchange" in probe)
        // Windows egress forcing + POSIX device binding.
        assertTrue("IP_UNICAST_IF" in direct)
        assertTrue("IPV6_UNICAST_IF" in direct)
        assertTrue("SO_BINDTODEVICE" in direct)
        assertTrue("IP_BOUND_IF" in direct)
        // No proxy-env dependence, no endpoint logging.
        assertFalse("HTTP_PROXY" in direct)
        assertFalse("println" in direct)
    }

    @Test
    fun logoutLandsOnLoginScreen() {
        assertTrue("wasSignedIn && !account.signedIn" in app)
        assertTrue("nav = NavState(Screen.Login, returnTo = Screen.Home)" in app)
    }
}

package com.flylink.desktop

import java.awt.Dimension
import java.awt.Font
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle
import javax.swing.JMenuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression: tray right-click menu Chinese labels rendered as
 * tofu boxes on en-US Windows. PR #19 set an explicit YaHei font
 * on the AWT native popup menu, but the Windows peer ignores
 * setFont and Yi's retest still showed tofu. The menu is now a
 * Swing JPopupMenu (self-painted, honours the explicit CJK font);
 * these tests pin the font choice, the built menu contents, and
 * the on-screen placement.
 */
class TrayMenuFontTest {

    @Test
    fun windowsPrefersYaHeiUi() {
        val available = setOf("Arial", "Microsoft YaHei UI", "SimSun")
        assertEquals(
            "Microsoft YaHei UI",
            chooseTrayFontFamily("Windows 11", available),
        )
    }

    @Test
    fun windowsFallsBackToSimSun() {
        val available = setOf("Arial", "simsun")
        assertEquals(
            "simsun",
            chooseTrayFontFamily("Windows 10", available),
        )
    }

    @Test
    fun macPrefersPingFang() {
        val available = setOf("Helvetica", "PingFang SC")
        assertEquals(
            "PingFang SC",
            chooseTrayFontFamily("Mac OS X", available),
        )
    }

    @Test
    fun noCjkFontInstalledReturnsNull() {
        assertNull(
            chooseTrayFontFamily("Windows 11", setOf("Arial", "Segoe UI")),
        )
    }

    @Test
    fun swingPopupCarriesChineseLabelsAndExplicitFont() {
        val font = Font("Microsoft YaHei UI", Font.PLAIN, 13)
        val popup = buildTrayPopupMenu(
            labels = TrayMenuLabels(
                status = "状态：未连接",
                action = "连接",
                actionEnabled = true,
                open = "打开 FlinkVPN",
                hide = "隐藏到托盘",
                exit = "退出",
            ),
            font = font,
            onAction = {},
            onOpen = {},
            onHide = {},
            onExit = {},
        )
        val items = popup.components.filterIsInstance<JMenuItem>()
        assertEquals(
            listOf("状态：未连接", "连接", "打开 FlinkVPN", "隐藏到托盘", "退出"),
            items.map { it.text },
        )
        // Every item must carry the explicit CJK font Swing will paint
        // with — this is what the native AWT menu ignored.
        assertTrue(items.all { it.font.family == "Microsoft YaHei UI" })
        assertFalse(items[0].isEnabled, "status row is display-only")
        assertTrue(items[1].isEnabled)
        assertTrue(popup.preferredSize.width >= 200)
    }

    @Test
    fun popupOpensAboveTaskbarClickAndStaysOnScreen() {
        val screen = Rectangle(0, 0, 1920, 1080)
        val insets = Insets(0, 0, 48, 0) // taskbar at the bottom
        val size = Dimension(220, 190)
        // Right-click on a tray icon near the bottom-right corner.
        val location = trayPopupLocation(Point(1850, 1050), size, screen, insets)
        assertEquals(1050 - 190, location.y, "menu opens above the click")
        assertTrue(location.x + size.width <= 1920, "clamped inside right edge")
        assertTrue(location.y >= 0)
        // Click with room below opens downward at the click point.
        val down = trayPopupLocation(Point(100, 100), size, screen, insets)
        assertEquals(Point(100, 100), down)
    }
}

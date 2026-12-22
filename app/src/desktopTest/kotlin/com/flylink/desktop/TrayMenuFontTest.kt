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
        // Segoe present too (every Win11): it must NOT win — it has
        // no CJK glyphs and AWT does no fallback (Yi tofu shot).
        val available = setOf(
            "Arial", "Segoe UI Variable Text", "Segoe UI",
            "Microsoft YaHei UI", "SimSun",
        )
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
        // Segoe alone is not enough: no CJK glyphs, no AWT
        // fallback — null keeps the logical default instead of
        // painting tofu with an explicit Segoe font.
        assertNull(
            chooseTrayFontFamily(
                "Windows 11",
                setOf("Arial", "Segoe UI Variable Text", "Segoe UI"),
            ),
        )
        assertNull(
            chooseTrayFontFamily("Windows 11", setOf("Arial")),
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
        assertTrue(items.all { it.font == font })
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
        // Above the icon, bottom a margin above the taskbar top
        // (usable bottom 1080-48), not merely above the click
        // point inside the taskbar.
        assertEquals(1080 - 48 - TRAY_POPUP_MARGIN - 190, location.y)
        assertTrue(location.y + size.height <= 1080 - 48, "bottom above taskbar")
        // Right edge aligned just past the icon, body to its left,
        // never flush with or past the right screen edge.
        assertEquals(1850 + 16, location.x + size.width)
        assertTrue(location.x + size.width <= 1920 - TRAY_POPUP_MARGIN)
        assertTrue(location.y >= TRAY_POPUP_MARGIN)
    }

    @Test
    fun popupAtExtremeCornerKeepsMarginOnEverySide() {
        // Yi's screenshot: menu jammed into the bottom-right
        // corner, flush with both edges. Even a click at the very
        // corner (and no taskbar inset reported) must keep margin.
        val screen = Rectangle(0, 0, 1920, 1080)
        val size = Dimension(280, 280)
        val location = trayPopupLocation(
            Point(1919, 1079), size, screen, Insets(0, 0, 0, 0),
        )
        assertTrue(location.x >= TRAY_POPUP_MARGIN)
        assertTrue(location.y >= TRAY_POPUP_MARGIN)
        assertTrue(location.x + size.width <= 1920 - TRAY_POPUP_MARGIN)
        assertTrue(location.y + size.height <= 1080 - TRAY_POPUP_MARGIN)
    }

    @Test
    fun physicalClickAt200PercentScalingConvertsToLogical() {
        // lucky: 2880x1920 physical at 200% scaling, logical
        // bounds 1440x960. Tray MouseEvent reports physical
        // pixels; feeding them into logical placement jammed
        // the menu into the bottom-right corner (Yi: 没修好).
        val screens = listOf(Rectangle(0, 0, 1440, 960) to 2.0)
        assertEquals(Point(1080, 940), logicalTrayClick(Point(2160, 1880), screens))
        // Menu then anchors above the icon, not the corner.
        val size = Dimension(220, 190)
        val location = trayPopupLocation(
            logicalTrayClick(Point(2160, 1880), screens),
            size,
            Rectangle(0, 0, 1440, 960),
            Insets(0, 0, 24, 0),
        )
        assertEquals(1080 + 16, location.x + size.width)
        assertTrue(location.x + size.width < 1440 - TRAY_POPUP_MARGIN)
        assertTrue(location.y + size.height <= 960 - 24)
    }

    @Test
    fun logicalClickPassesThroughUnchanged() {
        // 100% scaling / macOS / Linux: click already logical.
        val screens = listOf(Rectangle(0, 0, 1920, 1080) to 1.0)
        assertEquals(Point(1850, 1050), logicalTrayClick(Point(1850, 1050), screens))
        // Also unchanged when it lands inside logical bounds of
        // a scaled screen (left half at 200%).
        val scaled = listOf(Rectangle(0, 0, 1440, 960) to 2.0)
        assertEquals(Point(700, 900), logicalTrayClick(Point(700, 900), scaled))
    }

    @Test
    fun popupWithRoomBelowOpensBelowIcon() {
        val screen = Rectangle(0, 0, 1920, 1080)
        val insets = Insets(0, 0, 48, 0)
        val size = Dimension(220, 190)
        val down = trayPopupLocation(Point(1850, 100), size, screen, insets)
        assertEquals(100 + TRAY_POPUP_MARGIN, down.y)
        assertEquals(1850 + 16, down.x + size.width)
        // Left-edge click still clamps inside with margin.
        val left = trayPopupLocation(Point(4, 1050), size, screen, insets)
        assertEquals(TRAY_POPUP_MARGIN, left.x)
    }
}

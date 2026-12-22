package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Screenshot-tool fix guard (Yi 2026-12-22): Win+Shift+S /
 * PrintScreen died while a transparent FlyLink window was open.
 * The main window is opaque with DWM native rounded corners, the
 * tray popup is disposed on close, and the tray-menu invoker is
 * disposed with its menu — no hidden transparent / always-on-top
 * window stays resident. Real proof is the lucky capture with
 * the snipping tool actually opening; this pins the contract.
 */
class WindowsWindowChromeTest {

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
    fun dwmCornerPreferenceRoundsFloatingAndSquaresMaximized() {
        // Arc increased again (Yi 2026-12-22 evening): full round.
        assertEquals(DWMWCP_ROUND, dwmCornerPreference(maximized = false))
        assertEquals(2, DWMWCP_ROUND)
        assertEquals(DWMWCP_DONOTROUND, dwmCornerPreference(maximized = true))
        assertEquals(33, DWMWA_WINDOW_CORNER_PREFERENCE)
        assertEquals(34, DWMWA_BORDER_COLOR)
    }

    @Test
    fun windowsHostDetectionDegradesElsewhere() {
        assertTrue(isWindowsHost("Windows 11"))
        assertTrue(isWindowsHost("Windows 10"))
        assertFalse(isWindowsHost("Mac OS X"))
        assertFalse(isWindowsHost("Linux"))
    }

    @Test
    fun noResidentTransparentOrAlwaysOnTopWindow() {
        val main = source("src/desktopMain/kotlin/com/flylink/desktop/Main.kt")
        val tray = source("src/desktopMain/kotlin/com/flylink/desktop/TrayMenu.kt")
        val chrome =
            source("src/desktopMain/kotlin/com/flylink/desktop/WindowsWindowChrome.kt")
        // No transparent window at all; the tray quick popup is
        // an opaque Compose window composed only while visible
        // (Yi 2026-12-22: left click opens, right click popup).
        assertEquals(0, main.split("transparent = true").size - 1)
        assertTrue("if (trayPopupVisible)" in main)
        assertTrue("onRightClickPopup" in main)
        // No Swing menu list / invoker left in the tray path.
        assertTrue("JPopupMenu" !in tray)
        assertTrue("invoker" !in tray)
        // DWM path present and failure-swallowing (Win10 degrade).
        assertTrue("DwmSetWindowAttribute" in chrome)
        assertTrue("Native.getComponentID(window)" in chrome)
    }
}

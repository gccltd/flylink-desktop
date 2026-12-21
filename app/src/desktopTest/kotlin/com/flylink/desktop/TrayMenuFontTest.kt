package com.flylink.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Regression: tray right-click menu Chinese labels rendered as
 * tofu boxes on en-US Windows because the AWT popup used the
 * locale default Latin font. The tray menu must pick an installed
 * CJK-capable family explicitly, whatever the OS locale.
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
}

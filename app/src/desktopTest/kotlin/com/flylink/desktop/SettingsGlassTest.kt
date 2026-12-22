package com.flylink.desktop

import java.io.File
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Settings liquid-glass fix (2026-12-22): switch states must be
 * distinguishable by colour contrast alone, unavailable items
 * are locks (never fake switches), save feedback is latest-wins,
 * and autostart / kill switch are real wired switches
 * (Yi 2026-12-23), never locks or fake switches. Visual acceptance is the lucky real-machine
 * capture; this pins the measurable contract.
 */
class SettingsGlassTest {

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

    private fun luminance(rgb: Int): Double {
        fun channel(v: Int): Double {
            val c = v / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel((rgb shr 16) and 0xFF) +
            0.7152 * channel((rgb shr 8) and 0xFF) +
            0.0722 * channel(rgb and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    @Test
    fun switchAndTextContrastMeetWcag() {
        val white = 0xFFFFFF
        // Non-text state cues: >= 3:1 against the white panel.
        assertTrue(contrast(0x657A98, white) >= 3.0, "off track vs white")
        assertTrue(contrast(0x155CFF, white) >= 3.0, "on track vs white")
        assertTrue(contrast(0xFFFFFF, 0x657A98) >= 3.0, "thumb vs off track")
        assertTrue(contrast(0xFFFFFF, 0x155CFF) >= 3.0, "thumb vs on track")
        // Body / secondary text: >= 4.5:1.
        assertTrue(contrast(0x111111, white) >= 4.5, "body text")
        assertTrue(contrast(0x222222, white) >= 4.5, "secondary text")
        // Locked pill label stays readable on its own fill.
        assertTrue(contrast(0x222222, 0xEEF2F7) >= 4.5, "locked label")
    }

    @Test
    fun autostartAndKillSwitchAreRealSwitches() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        // No lock rows or disabled fake switches remain in Settings.
        assertFalse("LockedSettingRow(" in app)
        assertFalse("checked = false, enabled = false" in app)
        assertFalse("保护未生效" in app)
        // Both switches bind the persisted settings fields.
        assertTrue("checked = settings.launchAtStartup" in app)
        assertTrue("checked = settings.killSwitch" in app)
        // The tautological auto-connect description is gone.
        assertFalse("客户端启动后自动连接" in app)
        // One shared selector geometry.
        assertTrue("Modifier.width(168.dp).height(38.dp)" in app)
        // Main content panel is opaque surface (white in light,
        // navy in dark), not glass.
        assertTrue(".background(FlinkColors.Surface)\n                            .border(1.dp, FlinkColors.LineWrap" in app)
    }

    @Test
    fun saveGateIsLatestWins() {
        val gate = SettingsSaveGate()
        val first = gate.begin()
        val second = gate.begin()
        assertFalse(gate.isLatest(first), "older save must not win")
        assertTrue(gate.isLatest(second))
    }

    @Test
    fun changedFieldIsIdentifiedForRowErrors() {
        val base = UiSettings()
        assertEquals(
            SettingsField.AutoConnect,
            settingsFieldChanged(base, base.copy(autoConnect = true)),
        )
        assertEquals(
            SettingsField.MinimizeToTray,
            settingsFieldChanged(base, base.copy(minimizeToTray = false)),
        )
        assertEquals(
            SettingsField.Language,
            settingsFieldChanged(base, base.copy(language = UiLanguage.En)),
        )
        assertEquals(SettingsField.Other, settingsFieldChanged(base, base))
    }

    @Test
    fun accessibilityDetectionReadsRegistryAndEnv() {
        val registry = mapOf(
            ("HKCU\\Control Panel\\Desktop\\WindowMetrics" to "MinAnimate") to "0",
            ("HKCU\\Control Panel\\Accessibility\\HighContrast" to "Flags") to "0x7f",
            (
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize" to
                    "EnableTransparency"
                ) to "0x0",
        )
        val detected = detectUiAccessibility(
            osName = "Windows 11",
            env = emptyMap(),
            registryValue = { key, name -> registry[key to name] },
        )
        assertTrue(detected.reduceMotion)
        assertTrue(detected.highContrast)
        assertTrue(detected.transparencyOff)
        assertTrue(detected.solidSurfaces)

        val defaults = detectUiAccessibility(
            osName = "Linux", env = emptyMap(), registryValue = { _, _ -> null },
        )
        assertEquals(UiAccessibility(), defaults)

        val forced = detectUiAccessibility(
            osName = "Linux",
            env = mapOf("FLYLINK_REDUCE_MOTION" to "1"),
            registryValue = { _, _ -> null },
        )
        assertTrue(forced.reduceMotion)
        assertFalse(forced.highContrast)
    }
}

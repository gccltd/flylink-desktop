package com.flylink.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Autostart + Kill Switch wiring (Yi 2026-12-23): both switches
 * persist (theme/autoUpdateCheck fields untouched), autostart
 * drives real OS state, and the kill-switch choice reaches the
 * helper projection.
 */
class AutostartKillSwitchTest {

    @Test
    fun settingsPersistAndDefaultsOff() {
        assertFalse(UiSettings().launchAtStartup)
        assertFalse(UiSettings().killSwitch)
        val file = Files.createTempFile("flink-settings", ".properties").toFile()
        try {
            val changed = UiSettings(
                launchAtStartup = true,
                killSwitch = true,
                theme = UiTheme.Dark,
                autoUpdateCheck = false,
            )
            assertTrue(SettingsStore(file).save(changed))
            assertEquals(changed, SettingsStore(file).load())
        } finally {
            file.delete()
        }
        assertEquals(
            SettingsField.LaunchAtStartup,
            settingsFieldChanged(UiSettings(), UiSettings(launchAtStartup = true)),
        )
        assertEquals(
            SettingsField.KillSwitch,
            settingsFieldChanged(UiSettings(), UiSettings(killSwitch = true)),
        )
    }

    @Test
    fun windowsAutostartWritesAndDeletesRunKey() {
        // Advapi32 direct, no reg.exe (terminal flash, Yi 2026-12-23).
        val writes = mutableListOf<Triple<String, String, String>>()
        val ok = applyLaunchAtStartup(
            enabled = true,
            osName = "Windows 11",
            executable = "C:\\Program Files\\FlinkVPN\\FlyLink.exe",
            registryWrite = { k, n, d -> writes.add(Triple(k, n, d)); true },
        )
        assertTrue(ok)
        assertTrue(writes[0].first.endsWith("CurrentVersion\\Run"))
        assertEquals("FlinkVPN", writes[0].second)
        assertEquals(
            "\"C:\\Program Files\\FlinkVPN\\FlyLink.exe\"",
            writes[0].third,
        )
        var deleted = false
        assertTrue(
            applyLaunchAtStartup(
                enabled = false,
                osName = "Windows 11",
                executable = null,
                registryRead = { _, _ -> "\"C:\\FlyLink.exe\"" },
                registryDelete = { _, _ -> deleted = true; true },
            ),
        )
        assertTrue(deleted)
        assertFalse(
            applyLaunchAtStartup(
                enabled = true,
                osName = "Windows 11",
                executable = "C:\\FlyLink.exe",
                registryWrite = { _, _, _ -> false },
            ),
        )
        assertFalse(
            applyLaunchAtStartup(
                enabled = true,
                osName = "Windows 11",
                executable = null,
                registryWrite = { _, _, _ -> true },
            ),
        )
    }

    @Test
    fun linuxAutostartEntryRoundTrips() {
        val home = Files.createTempDirectory("flink-home").toFile()
        try {
            assertTrue(
                applyLaunchAtStartup(
                    enabled = true,
                    osName = "Linux",
                    executable = "/opt/flinkvpn/FlyLink",
                    homeDir = home,
                ),
            )
            val entry = File(home, ".config/autostart/flinkvpn.desktop")
            assertTrue(entry.isFile)
            assertTrue("Exec=\"/opt/flinkvpn/FlyLink\"" in entry.readText())
            assertTrue(
                applyLaunchAtStartup(
                    enabled = false,
                    osName = "Linux",
                    executable = null,
                    homeDir = home,
                ),
            )
            assertFalse(entry.exists())
        } finally {
            home.deleteRecursively()
        }
    }
}

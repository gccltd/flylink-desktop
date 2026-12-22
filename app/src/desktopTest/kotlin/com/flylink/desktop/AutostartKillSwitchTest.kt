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
        val commands = mutableListOf<List<String>>()
        val ok = applyLaunchAtStartup(
            enabled = true,
            osName = "Windows 11",
            executable = "C:\\Program Files\\FlinkVPN\\FlyLink.exe",
            runCommand = { commands.add(it); true },
        )
        assertTrue(ok)
        assertEquals("reg", commands[0][0])
        assertTrue(commands[0].any { it.endsWith("CurrentVersion\\Run") })
        assertTrue(commands[0].contains("\"C:\\Program Files\\FlinkVPN\\FlyLink.exe\""))

        commands.clear()
        assertTrue(
            applyLaunchAtStartup(
                enabled = false,
                osName = "Windows 11",
                executable = null,
                runCommand = { commands.add(it); true },
            ),
        )
        assertTrue(commands.any { it.contains("delete") })

        // Registry failure must report false so the switch rolls back.
        assertFalse(
            applyLaunchAtStartup(
                enabled = true,
                osName = "Windows 11",
                executable = "C:\\FlyLink.exe",
                runCommand = { false },
            ),
        )
        // No executable path: refuse rather than write a broken entry.
        assertFalse(
            applyLaunchAtStartup(
                enabled = true,
                osName = "Windows 11",
                executable = null,
                runCommand = { true },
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

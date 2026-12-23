package com.flylink.desktop

import java.io.File

/**
 * Launch-at-startup wiring (Yi 2026-12-23): the Settings switch
 * drives real OS state, never just a persisted flag.
 * - Windows: HKCU\...\CurrentVersion\Run value "FlinkVPN" pointing
 *   at the current executable (quoted). Per-user, no elevation.
 * - macOS: ~/Library/LaunchAgents/com.flinkvpn.desktop.plist.
 * - Linux: ~/.config/autostart/flinkvpn.desktop.
 * Returns true only when the OS state was actually applied; the
 * settings save rolls the switch back on false. Command runner and
 * executable path are injectable for tests.
 */
fun applyLaunchAtStartup(
    enabled: Boolean,
    osName: String = System.getProperty("os.name") ?: "",
    executable: String? = currentExecutablePath(),
    homeDir: File = File(System.getProperty("user.home")),
    registryWrite: (String, String, String) -> Boolean =
        ::writeWindowsRegistryString,
    registryRead: (String, String) -> String? =
        ::readWindowsRegistryValue,
    registryDelete: (String, String) -> Boolean =
        ::deleteWindowsRegistryValue,
): Boolean {
    val os = osName.lowercase()
    return when {
        "win" in os -> {
            val key = "HKCU\\Software\\Microsoft\\Windows\\" +
                "CurrentVersion\\Run"
            // Advapi32 directly: reg.exe flashed a terminal
            // window from the console-less GUI (Yi 2026-12-23).
            if (enabled) {
                val exe = executable?.takeIf { it.isNotBlank() }
                    ?: return false
                registryWrite(key, "FlinkVPN", "\"$exe\"")
            } else {
                registryRead(key, "FlinkVPN") == null ||
                    registryDelete(key, "FlinkVPN")
            }
        }
        "mac" in os || "darwin" in os -> {
            val plist = File(
                homeDir,
                "Library/LaunchAgents/com.flinkvpn.desktop.plist",
            )
            if (!enabled) {
                !plist.exists() || plist.delete()
            } else {
                val exe = executable?.takeIf { it.isNotBlank() }
                    ?: return false
                try {
                    plist.parentFile?.mkdirs()
                    plist.writeText(
                        """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                        <plist version="1.0"><dict>
                        <key>Label</key><string>com.flinkvpn.desktop</string>
                        <key>ProgramArguments</key><array><string>$exe</string></array>
                        <key>RunAtLoad</key><true/>
                        </dict></plist>
                        """.trimIndent() + "\n",
                    )
                    true
                } catch (e: Exception) {
                    false
                }
            }
        }
        else -> {
            val entry = File(homeDir, ".config/autostart/flinkvpn.desktop")
            if (!enabled) {
                !entry.exists() || entry.delete()
            } else {
                val exe = executable?.takeIf { it.isNotBlank() }
                    ?: return false
                try {
                    entry.parentFile?.mkdirs()
                    entry.writeText(
                        "[Desktop Entry]\nType=Application\n" +
                            "Name=FlinkVPN\nExec=\"$exe\"\n" +
                            "X-GNOME-Autostart-enabled=true\n",
                    )
                    true
                } catch (e: Exception) {
                    false
                }
            }
        }
    }
}

/** Current process executable (the packaged FlyLink.exe on Windows). */
fun currentExecutablePath(): String? = try {
    ProcessHandle.current().info().command().orElse(null)
} catch (e: Exception) {
    null
}


package com.flylink.desktop

import java.io.File
import java.util.concurrent.TimeUnit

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
    runCommand: (List<String>) -> Boolean = ::runAutostartCommand,
): Boolean {
    val os = osName.lowercase()
    return when {
        "win" in os -> {
            val key = "HKCU\\Software\\Microsoft\\Windows\\" +
                "CurrentVersion\\Run"
            if (enabled) {
                val exe = executable?.takeIf { it.isNotBlank() }
                    ?: return false
                runCommand(
                    listOf(
                        "reg", "add", key, "/v", "FlinkVPN",
                        "/t", "REG_SZ", "/d", "\"$exe\"", "/f",
                    ),
                )
            } else {
                // Deleting a missing value exits non-zero; that is
                // still the desired end state, so query first.
                if (!runCommand(listOf("reg", "query", key, "/v", "FlinkVPN"))) {
                    true
                } else {
                    runCommand(
                        listOf("reg", "delete", key, "/v", "FlinkVPN", "/f"),
                    )
                }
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

private fun runAutostartCommand(command: List<String>): Boolean = try {
    val process = ProcessBuilder(command)
        .redirectErrorStream(true)
        .start()
    process.inputStream.readBytes()
    if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        false
    } else {
        process.exitValue() == 0
    }
} catch (e: Exception) {
    false
}

package com.flylink.desktop

import java.util.concurrent.TimeUnit

/**
 * Detects the OS dark appearance for UiTheme.System (formal
 * batch 1B):
 * - Windows: HKCU ...\Themes\Personalize AppsUseLightTheme
 *   (0 = dark), the same registry the accessibility reader uses.
 * - macOS: `defaults read -g AppleInterfaceStyle` prints "Dark"
 *   in dark mode and fails (no such key) in light mode.
 * - Linux: GNOME `gsettings get org.gnome.desktop.interface
 *   color-scheme` ('prefer-dark'), falling back to gtk-theme
 *   containing "dark".
 * Any read failure reports light, so the shipped light palette
 * stays the safe default. FLYLINK_THEME=dark|light forces a
 * mode for acceptance runs. Command/registry readers are
 * injectable for tests.
 */
fun detectSystemDark(
    osName: String = System.getProperty("os.name") ?: "",
    env: Map<String, String> = System.getenv(),
    registryValue: (String, String) -> String? = ::readThemeRegistryValue,
    commandOutput: (List<String>) -> String? = ::runThemeCommand,
): Boolean {
    when (env["FLYLINK_THEME"]?.lowercase()) {
        "dark" -> return true
        "light" -> return false
    }
    val os = osName.lowercase()
    return when {
        "win" in os -> registryValue(
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion" +
                "\\Themes\\Personalize",
            "AppsUseLightTheme",
        )?.trim()?.let { it == "0" || it.equals("0x0", ignoreCase = true) }
            ?: false
        "mac" in os || "darwin" in os -> commandOutput(
            listOf("defaults", "read", "-g", "AppleInterfaceStyle"),
        )?.trim().equals("Dark", ignoreCase = true)
        else -> {
            val scheme = commandOutput(
                listOf(
                    "gsettings", "get",
                    "org.gnome.desktop.interface", "color-scheme",
                ),
            )?.trim()?.trim('\'', '"')?.lowercase()
            when (scheme) {
                "prefer-dark" -> true
                "prefer-light", "default" -> false
                else -> commandOutput(
                    listOf(
                        "gsettings", "get",
                        "org.gnome.desktop.interface", "gtk-theme",
                    ),
                )?.lowercase()?.contains("dark") == true
            }
        }
    }
}

private fun readThemeRegistryValue(key: String, valueName: String): String? =
    try {
        val process = ProcessBuilder("reg", "query", key, "/v", valueName)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null
        } else if (process.exitValue() != 0) {
            null
        } else {
            output.lineSequence()
                .firstOrNull { it.trimStart().startsWith(valueName) }
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.lastOrNull()
        }
    } catch (e: Exception) {
        null
    }

private fun runThemeCommand(command: List<String>): String? = try {
    val process = ProcessBuilder(command)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(2, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        null
    } else if (process.exitValue() != 0) {
        null
    } else {
        output
    }
} catch (e: Exception) {
    null
}

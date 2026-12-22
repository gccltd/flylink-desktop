package com.flylink.desktop

import java.util.concurrent.TimeUnit

/**
 * Reads the OS accessibility preferences that change material and
 * motion (settings liquid-glass fix 2026-12-22): reduced motion,
 * high contrast and transparency-off. On Windows these live in
 * the registry; anywhere else (or on any read failure) the glass
 * defaults stay. FLYLINK_REDUCE_MOTION / FLYLINK_HIGH_CONTRAST /
 * FLYLINK_TRANSPARENCY_OFF = 1 force a mode for acceptance runs.
 */
fun detectUiAccessibility(
    osName: String = System.getProperty("os.name") ?: "",
    env: Map<String, String> = System.getenv(),
    registryValue: (String, String) -> String? = ::readRegistryValue,
): UiAccessibility {
    fun forced(name: String): Boolean? = when (env[name]) {
        "1" -> true
        "0" -> false
        else -> null
    }
    var reduceMotion = false
    var highContrast = false
    var transparencyOff = false
    if (osName.contains("win", ignoreCase = true)) {
        // WindowMetrics\MinAnimate = "0" means window animation off.
        reduceMotion = registryValue(
            "HKCU\\Control Panel\\Desktop\\WindowMetrics", "MinAnimate",
        )?.trim() == "0"
        // HighContrast\Flags bit 0 (HCF_HIGHCONTRASTON).
        val flags = registryValue(
            "HKCU\\Control Panel\\Accessibility\\HighContrast", "Flags",
        )?.trim()
        val flagsValue = flags?.let {
            if (it.startsWith("0x", ignoreCase = true)) {
                it.drop(2).toLongOrNull(16)
            } else {
                it.toLongOrNull()
            }
        }
        highContrast = flagsValue != null && (flagsValue and 1L) != 0L
        // Personalize\EnableTransparency = 0 means transparency off.
        transparencyOff = registryValue(
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
            "EnableTransparency",
        )?.trim()?.let { it == "0" || it.equals("0x0", ignoreCase = true) } == true
    }
    return UiAccessibility(
        reduceMotion = forced("FLYLINK_REDUCE_MOTION") ?: reduceMotion,
        highContrast = forced("FLYLINK_HIGH_CONTRAST") ?: highContrast,
        transparencyOff = forced("FLYLINK_TRANSPARENCY_OFF") ?: transparencyOff,
    )
}

private fun readRegistryValue(key: String, valueName: String): String? = try {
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
        // Line shape: "    MinAnimate    REG_SZ    0"
        output.lineSequence()
            .firstOrNull { it.trimStart().startsWith(valueName) }
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.lastOrNull()
    }
} catch (e: Exception) {
    null
}

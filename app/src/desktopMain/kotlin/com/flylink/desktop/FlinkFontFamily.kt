package com.flylink.desktop

import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import java.awt.GraphicsEnvironment

/**
 * Desktop actual: ONE explicit installed system family for the
 * whole app, chosen from the [FlinkFontCandidates] table —
 * Segoe UI Variable Text on Windows (Skia falls back to YaHei
 * for CJK; the Swing tray menu cannot, so it picks YaHei UI
 * first instead), PingFang SC on macOS, Noto Sans CJK SC on
 * Linux.
 * Regular + Bold (+ italic variants for the logo mark) are
 * registered so weight/style matching stays inside that family
 * for Latin and Chinese alike instead of the SansSerif generic
 * splitting Latin to Segoe UI and Chinese to YaHei.
 *
 * Only when no candidate family is installed at all does this
 * fall back to the platform generic sans-serif — the same last
 * resort the tray menu keeps — rather than naming a missing
 * family and letting Skia substitute unpredictably.
 */
@OptIn(ExperimentalTextApi::class) // SystemFont is experimental in CMP 1.11
actual fun flinkSystemFontFamily(): FontFamily {
    val available = try {
        GraphicsEnvironment.getLocalGraphicsEnvironment()
            .availableFontFamilyNames.toSet()
    } catch (e: Exception) {
        emptySet()
    }
    val chosen = FlinkFontCandidates.choose(
        System.getProperty("os.name") ?: "",
        available,
    ) ?: return FontFamily.SansSerif
    return FontFamily(
        SystemFont(chosen, FontWeight.Normal, FontStyle.Normal),
        SystemFont(chosen, FontWeight(600), FontStyle.Normal),
        SystemFont(chosen, FontWeight(650), FontStyle.Normal),
        SystemFont(chosen, FontWeight.Bold, FontStyle.Normal),
        SystemFont(chosen, FontWeight(750), FontStyle.Normal),
        SystemFont(chosen, FontWeight.Normal, FontStyle.Italic),
        SystemFont(chosen, FontWeight.Bold, FontStyle.Italic),
        SystemFont(chosen, FontWeight(750), FontStyle.Italic),
    )
}

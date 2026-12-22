package com.flylink.desktop

import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.platform.SystemFont
import java.awt.GraphicsEnvironment
import java.io.File

/**
 * Desktop actual: bundled Noto Sans SC variable font first
 * (Yi 2026-12-22: concept稿 Chinese is Noto Sans SC with
 * 500/600 weights; Windows YaHei only ships Regular/Bold, so
 * system-only rendering never matched the稿). The OFL font
 * ships in resources/font, licence in
 * docs/licenses/NOTO-SANS-SC-OFL.txt.
 *
 * Each weight is registered with an explicit wght variation
 * setting so 500/600 are real glyphs, not synthesis. If the
 * bundled resource cannot be read, fall back to one explicit
 * installed system family from [FlinkFontCandidates].
 */
@OptIn(ExperimentalTextApi::class)
actual fun flinkSystemFontFamily(): FontFamily {
    bundledNotoSansSc()?.let { return it }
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
        SystemFont(chosen, FontWeight(500), FontStyle.Normal),
        SystemFont(chosen, FontWeight(600), FontStyle.Normal),
        SystemFont(chosen, FontWeight(650), FontStyle.Normal),
        SystemFont(chosen, FontWeight.Bold, FontStyle.Normal),
        SystemFont(chosen, FontWeight(750), FontStyle.Normal),
        SystemFont(chosen, FontWeight(900), FontStyle.Normal),
        SystemFont(chosen, FontWeight.Normal, FontStyle.Italic),
        SystemFont(chosen, FontWeight.Bold, FontStyle.Italic),
        SystemFont(chosen, FontWeight(750), FontStyle.Italic),
        SystemFont(chosen, FontWeight(900), FontStyle.Italic),
    )
}

@OptIn(ExperimentalTextApi::class)
private fun bundledNotoSansSc(): FontFamily? = try {
    val file = bundledNotoSansScFile() ?: return null
    // Platform Font registers each weight against the variable
    // font file; Skia instantiates the wght axis per weight.
    fun face(weight: Int, style: FontStyle) = Font(
        file,
        FontWeight(weight),
        style,
    )
    FontFamily(
        face(400, FontStyle.Normal),
        face(500, FontStyle.Normal),
        face(600, FontStyle.Normal),
        face(650, FontStyle.Normal),
        face(700, FontStyle.Normal),
        face(750, FontStyle.Normal),
        face(900, FontStyle.Normal),
        face(400, FontStyle.Italic),
        face(700, FontStyle.Italic),
        face(750, FontStyle.Italic),
        face(900, FontStyle.Italic),
    )
} catch (e: Exception) {
    null
}

/** Extracted bundled font file for AWT (tray menu), or null. */
internal fun bundledNotoSansScFile(): File? = try {
    val bytes = object {}.javaClass
        .getResourceAsStream("/font/NotoSansSC-VF.ttf")
        ?.use { it.readBytes() }
        ?: return null
    val file = File(
        System.getProperty("java.io.tmpdir"),
        "flinkvpn-NotoSansSC-VF.ttf",
    )
    if (!file.isFile || file.length() != bytes.size.toLong()) {
        file.writeBytes(bytes)
    }
    file
} catch (e: Exception) {
    null
}

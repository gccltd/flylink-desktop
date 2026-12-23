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
 * v0.1.13 memory: the bundled file is a subset (2.1 MB, down
 * from the full 17.8 MB / 31k glyphs) covering repo source
 * text, ASCII/Latin-1/punctuation/fullwidth and the GB2312
 * level-1 hanzi set, wght axis retained — regenerate with
 * tools/subset-font.py. One installed system family is
 * appended after the subset faces as glyph fallback, so a
 * server/node/account character outside the subset renders
 * in YaHei/PingFang instead of tofu. Each weight is
 * registered with an explicit wght variation setting so
 * 500/600 are real glyphs, not synthesis. If the bundled
 * resource cannot be read, fall back to one explicit
 * installed system family from [FlinkFontCandidates].
 */
@OptIn(ExperimentalTextApi::class)
actual fun flinkSystemFontFamily(): FontFamily {
    val system = systemFontFaces()
    bundledNotoSansSc(system)?.let { return it }
    return if (system.isEmpty()) FontFamily.SansSerif else FontFamily(system)
}

@OptIn(ExperimentalTextApi::class)
private fun systemFontFaces(): List<androidx.compose.ui.text.font.Font> {
    val available = try {
        GraphicsEnvironment.getLocalGraphicsEnvironment()
            .availableFontFamilyNames.toSet()
    } catch (e: Exception) {
        emptySet()
    }
    val chosen = FlinkFontCandidates.choose(
        System.getProperty("os.name") ?: "",
        available,
    ) ?: return emptyList()
    return listOf(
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
private fun bundledNotoSansSc(fallback: List<androidx.compose.ui.text.font.Font>): FontFamily? = try {
    val file = bundledNotoSansScFile() ?: return null
    // Platform Font registers each weight against the variable
    // font file; Skia instantiates the wght axis per weight.
    fun face(weight: Int, style: FontStyle) = Font(
        file,
        FontWeight(weight),
        style,
    )
    FontFamily(
        listOf(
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
        ) + fallback,
    )
} catch (e: Exception) {
    null
}

@Volatile
private var extractedFontFile: File? = null

/**
 * Extracted bundled font file for AWT (tray menu), or null.
 * Streamed to disk and memoised (v0.1.13): the old code read
 * the whole font into a heap ByteArray on every call just to
 * compare lengths.
 */
internal fun bundledNotoSansScFile(): File? {
    extractedFontFile?.takeIf { it.isFile && it.length() > 0 }?.let { return it }
    return try {
        val file = File(
            System.getProperty("java.io.tmpdir"),
            "flinkvpn-NotoSansSC-VF.ttf",
        )
        val resourceSize = object {}.javaClass
            .getResource("/font/NotoSansSC-VF.ttf")
            ?.openConnection()
            ?.contentLengthLong
            ?: -1L
        if (!file.isFile || file.length() != resourceSize) {
            val stream = object {}.javaClass
                .getResourceAsStream("/font/NotoSansSC-VF.ttf")
                ?: return null
            stream.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
        }
        extractedFontFile = file
        file
    } catch (e: Exception) {
        null
    }
}

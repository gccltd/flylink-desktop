package com.flylink.desktop

import java.io.File
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Font-unification guard (2026-12-21): one explicit system family
 * and one token scale for the whole app. Before this, 53 call
 * sites wrote fontSize=/fontWeight=/copy(font...) directly, the
 * generic SansSerif split Latin (Segoe UI) from Chinese (YaHei),
 * and Medium/SemiBold Chinese was synthesised because YaHei only
 * ships Regular/Bold.
 *
 * This test scans the main sources and fails if font properties
 * are written anywhere except the token definitions. Exemptions,
 * with reasons:
 * - FlinkType.kt — the token definitions themselves.
 * - FlinkFontFamily.kt (desktop/android actuals) — constructs the
 *   one FontFamily from SystemFont weights; no sizes.
 * - TrayMenu.kt — Swing/AWT cannot consume a Compose TextStyle,
 *   so it builds a java.awt.Font; its size must come from the
 *   FlinkType.Small token (asserted below), never a literal.
 * - Test sources (this file) — they contain the forbidden
 *   patterns as string literals to search for.
 */
class FlinkTypeSourceTest {

    private fun mainSourceFiles(): List<File> {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val appSrc = File(dir, "app/src")
            val moduleSrc = File(dir, "src")
            val root = when {
                File(appSrc, "commonMain").isDirectory -> appSrc
                File(moduleSrc, "commonMain").isDirectory -> moduleSrc
                else -> null
            }
            if (root != null) {
                return listOf("commonMain", "desktopMain", "androidMain")
                    .map { File(root, it) }
                    .filter { it.isDirectory }
                    .flatMap { it.walkTopDown().filter { f -> f.extension == "kt" } }
            }
            dir = dir.parentFile
        }
        error("could not locate app/src from ${System.getProperty("user.dir")}")
    }

    @Test
    fun noFontPropertiesOutsideTokenDefinitions() {
        val forbidden = listOf(
            Regex("""fontSize\s*="""),
            Regex("""fontWeight\s*="""),
            Regex("""fontStyle\s*="""),
            Regex("""letterSpacing\s*="""),
            Regex("""\.copy\(\s*font"""),
            Regex("""FontWeight\.(Medium|SemiBold|ExtraBold|Light|Thin|Black)"""),
            Regex("""FontFamily\.SansSerif"""),
        )
        val exempt = setOf("FlinkType.kt", "FlinkFontFamily.kt", "TrayMenu.kt")
        val violations = mutableListOf<String>()
        for (file in mainSourceFiles()) {
            if (file.name in exempt) continue
            file.readLines().forEachIndexed { index, line ->
                for (pattern in forbidden) {
                    if (pattern.containsMatchIn(line)) {
                        violations += "${file.name}:${index + 1}: ${line.trim()}"
                    }
                }
            }
        }
        assertTrue(
            violations.isEmpty(),
            "font properties outside FlinkType tokens:\n" + violations.joinToString("\n"),
        )
    }

    @Test
    fun trayFontSizeComesFromSmallToken() {
        assertEquals(FlinkType.Small.fontSize.value.toInt(), trayMenuFont().size)
        assertEquals(13, trayMenuFont().size)
    }

    @Test
    fun tokensUseConceptWeightsAndZeroLetterSpacing() {
        for (token in FlinkType.all) {
            assertTrue(
                token.fontWeight in listOf(
                    FontWeight.Normal, FontWeight(500), FontWeight(600),
                    FontWeight(650), FontWeight.Bold, FontWeight(750),
                    FontWeight(900),
                ),
                "token weight off the稿 scale, was ${token.fontWeight}",
            )
            // Only the logotype carries -0.85 tracking (交互稿).
            // Tokens are getters now (theme-dynamic colour), so
            // identify the wordmark by its tracking, not identity.
            if (token.letterSpacing != 0.sp) {
                // Wordmark boldened to 900 (Yi 2026-12-22).
                assertEquals(FontWeight(900), token.fontWeight)
                assertEquals((-0.85f).sp, token.letterSpacing)
            } else {
                assertEquals(0.sp, token.letterSpacing)
            }
            assertTrue(token.fontFamily === FlinkType.family)
        }
    }

    @Test
    fun tokenSizesStayOnTheScale() {
        val allowed = setOf(11f, 12f, 13f, 14f, 15f, 16f, 17f, 18f, 20f, 21f, 22f, 24f, 26f, 28f, 30f, 32f, 34f)
        for (token in FlinkType.all) {
            assertTrue(
                token.fontSize.value in allowed,
                "token size ${token.fontSize} is off the unified scale",
            )
        }
        // Node page title must match every other page title.
        assertEquals(26.sp, FlinkType.PageTitle.fontSize)
    }

    @Test
    fun sharedCandidateTablePrefersExplicitSystemFamilies() {
        assertEquals("Noto Sans SC", FlinkFontCandidates.forOs("Windows 11").first())
        assertEquals("PingFang SC", FlinkFontCandidates.forOs("Mac OS X").first())
        assertEquals("Noto Sans CJK SC", FlinkFontCandidates.forOs("Linux").first())
        assertEquals(
            "Microsoft YaHei",
            FlinkFontCandidates.choose("Windows 11", setOf("Arial", "Microsoft YaHei")),
        )
        // Tray menu is the exception: AWT has no font fallback, so
        // its Windows list is CJK-first and Segoe-free (tofu fix).
        assertEquals("Noto Sans SC", trayFontCandidates("Windows 11").first())
        assertTrue(trayFontCandidates("Windows 11").none { it.contains("Segoe") })
    }
}

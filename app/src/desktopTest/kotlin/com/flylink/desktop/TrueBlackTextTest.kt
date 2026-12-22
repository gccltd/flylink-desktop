package com.flylink.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * True-black text guard (Yi 2026-12-22): PR #67 moved settings/nav
 * to the Ink token, but Ink was deep blue-grey and body weights
 * were 400/500, so the settings screen still read grey in Yi's
 * screenshot. Text tokens are now #111111 / #222222 and every
 * type token is at least weight 500. Brand blue, status green/red
 * and light borders/backgrounds are deliberately unchanged.
 */
class TrueBlackTextTest {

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
                    .flatMap {
                        it.walkTopDown().filter { f -> f.extension == "kt" }
                    }
            }
            dir = dir.parentFile
        }
        error("could not locate app/src from ${System.getProperty("user.dir")}")
    }

    @Test
    fun textTokensAreTrueBlackAndBrandStatusSurvive() {
        assertEquals(Color(0xFF111111), FlinkColors.Ink)
        assertEquals(Color(0xFF111111), FlinkColors.BodyDark)
        assertEquals(Color(0xFF222222), FlinkColors.Secondary)
        assertEquals(Color(0xFF222222), FlinkColors.Placeholder)
        assertEquals(Color(0xFF222222), FlinkColors.Muted)
        // Selected/link blue and status colours stay as they were.
        assertEquals(Color(0xFF155CFF), FlinkColors.Brand)
        assertEquals(Color(0xFF00875D), FlinkColors.ConnectedText)
        assertEquals(Color(0xFFCA453F), FlinkColors.DangerText)
    }

    @Test
    fun noBlueGreyTextColourRemainsInMainSources() {
        val banned = listOf(
            "14233C", "51647F", "66788F", "5B6B82", "263D5E",
            "8A9BB0", "344963",
            // Tray menu AWT triplets for the same blue-grey text.
            "0x1A, 0x23, 0x33", "0x8A, 0x94, 0xA6",
        )
        val violations = mutableListOf<String>()
        for (file in mainSourceFiles()) {
            val text = file.readText()
            for (hex in banned) {
                if (hex in text) violations += "${file.name}: $hex"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "blue-grey text colours remain: $violations",
        )
        // Tray quick popup text is the same true black as the app.
        val app = mainSourceFiles().first { it.name == "App.kt" }
            .readText()
        val popup = app.substring(app.indexOf("fun TrayPopupContent"))
        assertTrue("color = FlinkColors.Ink, maxLines = 1" in popup)
    }

    @Test
    fun everyTypeTokenIsAtLeastWeight500() {
        for (token in FlinkType.all) {
            assertTrue(
                (token.fontWeight ?: FontWeight.Normal).weight >= 500,
                "token weight below 500 reads grey: ${token.fontWeight}",
            )
            assertEquals(FlinkColors.Ink, token.color)
        }
        assertEquals(FontWeight(600), FlinkType.Nav.fontWeight)
        assertEquals(FontWeight(650), FlinkType.NavSelected.fontWeight)
        assertEquals(FontWeight(600), FlinkType.RowTitle.fontWeight)
        assertEquals(FontWeight(500), FlinkType.Caption.fontWeight)
        assertEquals(FontWeight(500), FlinkType.Body.fontWeight)
        assertEquals(FontWeight(500), FlinkType.Small.fontWeight)
        assertEquals(FontWeight(500), FlinkType.Micro.fontWeight)
        assertEquals(FontWeight(500), FlinkType.PersonSub.fontWeight)
        assertEquals(FontWeight(600), FlinkType.Footer.fontWeight)
    }
}

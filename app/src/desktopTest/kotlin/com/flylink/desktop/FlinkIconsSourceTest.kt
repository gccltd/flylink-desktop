package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Icon system guard (Yi 2026-12-21): in-app icons are Lucide
 * glyphs (ISC / Feather-derived MIT, commercial use permitted)
 * rendered with our liquid-glass tile; the licence text and
 * notices ship with the repo. Brand marks stay untouched.
 * Visual acceptance is the lucky real-machine capture.
 */
class FlinkIconsSourceTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText()
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText()
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    @Test
    fun lucideGlyphsGlassTilesAndLicenceArePresent() {
        val icons = source("src/commonMain/kotlin/com/flylink/desktop/FlinkIcons.kt")
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        val account = source("src/commonMain/kotlin/com/flylink/desktop/AccountSections.kt")
        val licence = source("docs/licenses/LUCIDE-LICENSE.txt")
        val notices = source("THIRD-PARTY-NOTICES.md")

        // Glass tile renderer, no shadow of its own.
        assertTrue("fun LiquidGlassIcon" in icons)
        assertTrue("specular" in icons.lowercase() || "Specular" in icons)
        assertTrue(".shadow(" !in icons)
        // Settings icons use the glass tiles; nav rows are bare
        // Lucide 18px stroke 1.75 (交互稿). Account center
        // (v0.1.16 concept) is a blue/white divider hierarchy with
        // light list rows, NOT card/glass-tile based: its icons
        // are bare Lucide glyphs and no glass tile returns there.
        assertTrue(app.split("LiquidGlassIcon(").size - 1 >= 1)
        assertTrue("sizeDp = 18, color = color, strokeWidth = 1.75f" in app)
        assertTrue("FlinkIconGlyph(entry.icon, 20, AccountTokens.Primary)" in account)
        assertTrue("LiquidGlassIcon(" !in account)
        // Licence + notices travel with the glyphs.
        assertTrue("ISC License" in licence)
        assertTrue("Copyright (c) 2026 Lucide Icons and Contributors" in licence)
        assertTrue("The MIT License (MIT)" in licence)
        assertTrue("Lucide" in notices)
        // Brand marks are not Lucide replacements.
        assertTrue("private fun TelegramIcon(" in app)
        assertTrue("private fun GitHubIcon(" in app)
    }
}

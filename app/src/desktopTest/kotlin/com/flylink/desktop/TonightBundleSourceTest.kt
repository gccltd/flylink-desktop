package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tonight-bundle guard (Yi 2026-12-22): integration of #43
 * settings glass + #44 unified shadow + #47 single instance on
 * main #46, plus lower window arc, line wrap, no nav container,
 * liquid-glass selection, dropdown capsule with check on the
 * right, and the official site gradient-F icon everywhere.
 * Visual proof is the lucky real-machine capture set; this pins
 * the source contract.
 */
class TonightBundleSourceTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText().replace("\r\n", "\n")
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    private fun repoFile(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    @Test
    fun officialIconWiredEverywhere() {
        val gradle = source("build.gradle.kts")
        val main = source("src/desktopMain/kotlin/com/flylink/desktop/Main.kt")
        val tray = source("src/desktopMain/kotlin/com/flylink/desktop/TrayMenu.kt")
        assertTrue("icon/flinkvpn.ico" in gradle)
        assertTrue("iconFile.set(" in gradle)
        // Main window + tray quick popup share the official icon.
        assertEquals(2, main.split("icon = windowIcon").size - 1)
        assertTrue("/icon/flinkvpn-256.png" in main)
        assertTrue("/icon/flinkvpn-64.png" in tray)
        // No pure-blue tile tray icon any more.
        assertFalse("fillRoundRect" in tray)
        // Multi-size ico really present (16..256 entries).
        val ico = repoFile("icon/flinkvpn.ico").readBytes()
        assertTrue(ico.size > 10_000, "ico bytes=${ico.size}")
        assertEquals(0, ico[0].toInt())
        assertEquals(1, ico[2].toInt()) // ICONDIR type=icon
        assertTrue(ico[4].toInt() >= 7, "ico entries=${ico[4]}")
        // Source svg is the official gradient F paths.
        val svg = repoFile("icon/flinkvpn-source-favicon.svg").readText()
        assertTrue("#00d4ff" in svg && "#006eff" in svg && "#6e00ff" in svg)
        assertTrue("M368 318 Q560 282 812 268" in svg)
    }

    @Test
    fun navDropdownAndShellContract() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        // No nav container wrap; liquid-glass sliding capsule.
        assertFalse(".glassSurface(20)" in app)
        assertTrue("No nav container wrap" in app)
        assertTrue("0xFFB9D9FF" in app && "clamp(180,20%,216)" in app)
        // Liquid glass (six-group audit): capsule fill stays
        // translucent (alpha <= 0.48), rim is a gradient stroke.
        assertTrue("alpha = 0.42f" in app && "Rim/specular" in app)
        assertFalse("alpha = 0.86f" in app)
        // Dropdown: transparent light-blue selected row, menu
        // width equals the 168dp trigger (aligned, not oversized).
        assertTrue("0xFF7FB2FF).copy(alpha = 0.26f)" in app)
        assertFalse("Modifier.width(196.dp)" in app)
        // Dropdowns per 交互稿 (Yi 2026-12-22): one rounded
        // menu shape drives surface+border+shadow (no clipped
        // corners), selected row is a light-blue rounded row
        // with blue semibold label and check right, both menus.
        assertEquals(
            2, app.split("shape = FlinkMenuShape").size - 1,
        )
        // One shared menu row paints selected + hover washes.
        assertEquals(
            1, app.split("FlinkColors.SelectedMenuBg").size - 1,
        )
        // No 999dp dropdown capsule remains; the only 999dp
        // shapes left are the Yi-approved "通过 FlinkVPN 登录"
        // hairline capsule (2026-12-22) and the 下载更新
        // capsule in Settings > 关于/检查更新 (2026-12-23).
        // The locked-setting pill is gone: autostart and kill
        // switch are real switches now (2026-12-23).
        assertEquals(
            2, app.split("RoundedCornerShape(999.dp)").size - 1,
        )
        // Line wrap on the opaque shell + main panel.
        assertTrue("FlinkColors.LineWrap" in app)
        // Exactly one raw shadow call (the softShadow helper).
        assertEquals(1, Regex("""\.shadow\(""").findAll(app).count())
    }
}

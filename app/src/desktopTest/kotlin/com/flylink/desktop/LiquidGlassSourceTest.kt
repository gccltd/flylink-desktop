package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Liquid-glass guard (Yi 2026-12-22): floating rounded window
 * shell, one sliding capsule in the nav, glass floating layers
 * over the Atlas art, and the original hand-drawn F logo paths
 * above the nav. Material scope fix (same day): the main
 * content panel is opaque white so sky waves never cross body
 * text or controls. Visual acceptance is the lucky real-machine
 * capture; this only pins the source contract.
 */
class LiquidGlassSourceTest {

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

    @Test
    fun glassShellNavCapsuleAndOriginalLogoArePresent() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        val main = source("src/desktopMain/kotlin/com/flylink/desktop/Main.kt")
        // 22dp floating window shell, square when maximized.
        assertTrue("val glassRadius = if (windowMaximized) 0 else 22" in app)
        assertTrue("transparent = true" in main)
        assertTrue("windowMaximized = mainWindowState.placement" in main)
        // Glass surfaces + capsule nav selection.
        assertTrue("fun Modifier.glassSurface" in app)
        assertTrue("RoundedCornerShape(24.dp)" in app)
        // Single sliding capsule, solid fill + complete edge.
        assertTrue("capsuleY.animateTo(" in app)
        assertTrue(".background(FlinkColors.SelectedBg)" in app)
        // Main panel opaque white (no glass over settings text).
        assertTrue(".background(Color.White)" in app)
        // Original badge F paths, not a redrawn approximation.
        assertTrue("M368 318 Q560 282 812 268" in app)
        assertTrue("M446 518 Q580 496 696 488" in app)
    }
}

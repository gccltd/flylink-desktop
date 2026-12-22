package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Liquid-glass guard (Yi 2026-12-22): glass nav panel with capsule
 * selection, glass cards over the Atlas art, and the original
 * hand-drawn F logo paths above the nav. The main window itself
 * is opaque with native DWM rounded corners (screenshot-tool
 * fix, same day) — never a transparent main window again. Visual
 * acceptance is the lucky real-machine capture; this only pins
 * the source contract so a refactor cannot quietly revert to
 * flat white panels or a layered main window.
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
        // Opaque edge-to-edge shell; DWM rounds the native window.
        assertTrue("val glassRadius" !in app)
        assertTrue("applyWindowsWindowChrome(window, maximized)" in main)
        // No transparent window; tray left click opens the app,
        // right click toggles the quick popup card (Yi 2026-12-22).
        assertTrue(main.split("transparent = true").size - 1 == 0)
        assertTrue("trayPopupVisible" in main)
        assertTrue("onRightClickPopup" in main)
        assertTrue("windowMaximized = mainWindowState.placement" in main)
        // Glass surfaces + capsule nav selection.
        assertTrue("fun Modifier.glassSurface" in app)
        assertTrue("RoundedCornerShape(26.dp)" in app)
        // Single sliding liquid-glass capsule, no nav container
        // wrap, no capsule shadow (Yi 2026-12-22 tonight bundle).
        assertTrue("capsuleY.animateTo(" in app)
        // Nav wash fades alpha only: colour animation to
        // Color.Transparent interpolates RGB toward black and
        // flashed the row grey then white (Yi 2026-12-22).
        assertTrue("washHue.copy(alpha = washAlpha)" in app)
        assertTrue("0xFFB9D9FF" in app && "spot" in app && "Rim/specular" in app)
        assertTrue(".glassSurface(20)" !in app)
        // Main panel opaque surface (white in light; no glass
        // over settings text in either theme).
        assertTrue(".background(FlinkColors.Surface)" in app)
        // Original badge F paths, not a redrawn approximation.
        assertTrue("M368 318 Q560 282 812 268" in app)
        assertTrue("M446 518 Q580 496 696 488" in app)
    }
}

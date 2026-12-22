package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Window-control size guard (Yi 2026-12-22): side-by-side
 * with a native Windows window at 200% scaling, the native
 * caption buttons measure 46 logical wide with 10 logical
 * glyph ink on all three keys; ours were 42 wide with only
 * 5-8 ink and read visibly smaller. Glyph sizes below are
 * picked per path span (Minus 14/24, Square 18/24, Copy
 * 20/24, X 12/24 of the 24-unit view box) so span + stroke
 * lands at ~10dp ink each, matching the system. Visual
 * proof is the lucky real-machine shot; this pins source.
 */
class WindowControlsSourceTest {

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
    fun captionButtonsMatchSystemSize() {
        val main = source("src/desktopMain/kotlin/com/flylink/desktop/Main.kt")
        // System caption width and scaled hover pill.
        assertTrue("Modifier.width(46.dp).fillMaxHeight()" in main)
        assertTrue("Modifier.size(width = 38.dp, height = 34.dp)" in main)
        assertFalse("Modifier.width(42.dp)" in main)
        // ~10dp glyph ink per key (see class doc for spans).
        assertTrue("FlinkIconGlyph(FlinkIcon.Minus, 15, color, strokeWidth = 1.6f)" in main)
        assertTrue("WindowPlacement.Maximized) 11 else 12" in main)
        assertTrue("FlinkIconGlyph(FlinkIcon.X, 18, color, strokeWidth = 1.35f)" in main)
        assertFalse("FlinkIcon.Minus, 10" in main)
        assertFalse("FlinkIcon.X, 10" in main)
    }
}

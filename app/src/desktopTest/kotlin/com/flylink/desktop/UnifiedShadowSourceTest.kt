package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unified soft-shadow guard (Yi 2026-12-22): the window showed
 * several stacked shadows (shell 18dp, home float 14dp, tray
 * 12dp, power ring 10dp, panel/card/node float 6dp, capsule
 * 3-6dp, buttons 2dp, dialog default-black 16dp, all at alpha
 * 0.22), reading as dark bands down the left edge. Contract:
 * ONE token (FlinkShadow, alpha 0.11, 7dp) applied via
 * softShadow ONLY to truly floating layers; inner planes are
 * flat (light line / fill defines the edge); hover/selected
 * change fill only, with no ripple indication and no geometry
 * shift. Visual acceptance is the lucky real-machine capture;
 * this pins the source contract so a new shadow cannot creep
 * back in one component at a time.
 */
class UnifiedShadowSourceTest {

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

    private val app get() = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
    private val split get() = source("src/commonMain/kotlin/com/flylink/desktop/SplitModeUi.kt")
    private val account get() = source("src/commonMain/kotlin/com/flylink/desktop/AccountSections.kt")

    @Test
    fun singleSoftShadowTokenOnly() {
        // One token, soft alpha, one elevation.
        assertTrue("internal object FlinkShadow" in app)
        assertTrue("Color(0xFF1A4FA0).copy(alpha = 0.11f)" in app)
        assertTrue("val Elevation = 7.dp" in app)
        // The old heavy colour is gone everywhere.
        for (src in listOf(app, split, account)) {
            assertFalse("GlassShadow" in src)
            assertFalse("0xFF1A4FA0).copy(alpha = 0.22f" in src)
        }
        // Exactly one raw .shadow( call in the whole UI: inside
        // the softShadow helper itself.
        val rawShadows = listOf(app, split, account)
            .sumOf { Regex("""\.shadow\(""").findAll(it).count() }
        assertEquals(1, rawShadows)
        assertTrue("internal fun Modifier.softShadow(shape: Shape)" in app)
        // No numeric elevation anywhere except the token (7dp)
        // and flat zeros.
        val elevations = listOf(app, split, account).flatMap { src ->
            Regex("""[Ee]levation = (\d+)\.dp""").findAll(src)
                .map { it.groupValues[1].toInt() }
        }
        assertTrue(elevations.all { it == 0 || it == 7 }, "elevations=$elevations")
        assertEquals(1, elevations.count { it == 7 })
    }

    @Test
    fun floatingLayersUseTokenInnerPlanesFlat() {
        // Floating layers take the token: home bottom float,
        // node bottom float, rule drawer, confirm dialog,
        // dropdowns. Tray popup is opaque white with native DWM
        // shadow (Yi 2026-12-22), no inner glass shadow. The window
        // shell itself is opaque with DWM native corners/shadow
        // (#46 screenshot fix + tonight bundle): no inner
        // shell shadow stacking on the native one.
        assertFalse("glassRadius" in app)
        assertTrue(".softShadow(shape)" in app) // home bottom float
        assertTrue(".softShadow(RoundedCornerShape(16.dp))" in app) // node float
        assertFalse("glassSurface(22, strong = true, floating = true)" in app) // tray opaque
        assertTrue(".softShadow(" in split) // drawer
        assertTrue(".softShadow(RoundedCornerShape(16.dp))" in split) // dialog
        assertEquals(
            2,
            Regex("shadowElevation = FlinkShadow.Elevation").findAll(app).count(),
        )
        // glassSurface is flat unless floating is explicit.
        assertTrue("floating: Boolean = false" in app)
        assertTrue("if (floating) Modifier.softShadow(shape) else Modifier" in app)
        // Inner planes pass no elevation/floating: cards are
        // flat and no glassSurface floats any more.
        assertTrue("modifier.glassSurface(radius)" in app)
        assertEquals(0, Regex("""floating = true\)""").findAll(app).count())
        assertFalse("elevation = 6" in app)
        assertFalse("elevation = 12" in app)
        // Buttons flat in every state (hover included): every
        // filled Button carries flatButtonElevation().
        val filledButtons = listOf(app, split).sumOf {
            Regex("""(?m)^\s*Button\(""").findAll(it).count()
        }
        val flatButtons = listOf(app, split).sumOf {
            Regex("""elevation = flatButtonElevation\(\)""").findAll(it).count()
        }
        assertEquals(filledButtons, flatButtons)
        assertTrue("hoveredElevation = 0.dp" in app)
    }

    @Test
    fun hoverAndSelectedAreFillOnlyNoIndication() {
        // Segmented mode switch: hover wash, no ripple, no shadow.
        assertTrue("segHovered -> FlinkColors.RowHover" in split)
        assertTrue("indication = null" in split)
        // Node rows: hover wash, selected fill + left bar, no ripple.
        assertTrue("rowHovered && usable -> FlinkColors.RowHover" in app)
        assertTrue("highlighted -> FlinkColors.SelectedBg" in app)
        // Nav items: hover wash + no ripple; capsule has no shadow
        // (covered by the single raw .shadow( assertion above).
        assertTrue("Surface.copy(alpha = 0.55f)" in app)
        val nullIndications = Regex("indication = null").findAll(app).count()
        assertTrue(nullIndications >= 2, "indication=null count=$nullIndications")
        // The single hover wash colour.
        assertTrue("val RowHover: Color get() = pick(Color(0xFFF5F9FF)" in app)
    }
}

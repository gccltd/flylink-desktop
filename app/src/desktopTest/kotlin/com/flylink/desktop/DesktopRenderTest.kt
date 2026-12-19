package com.flylink.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat

class DesktopRenderTest {
    /**
     * Headless offscreen render of the formal UI shell via Skiko software
     * rendering: proves the desktop runtime actually draws, not just
     * compiles. Asserts a non-blank frame; no evidence files are written
     * into the repository.
     */
    @Test
    fun headlessRenderProducesNonBlankFrame() {
        val scene = ImageComposeScene(width = 800, height = 600, density = Density(1f)) {
            FlyLinkApp()
        }
        try {
            val image = scene.render()
            val data = image.encodeToData(EncodedImageFormat.PNG)
            assertTrue(data != null && data.size > 1000, "PNG encode failed or suspiciously small")

            val bitmap = org.jetbrains.skia.Bitmap()
            bitmap.allocPixels(image.imageInfo)
            assertTrue(image.readPixels(bitmap, 0, 0), "readPixels failed")
            val colors = HashSet<Int>()
            var y = 0
            while (y < 600) {
                var x = 0
                while (x < 800) {
                    colors.add(bitmap.getColor(x, y))
                    x += 8
                }
                y += 8
            }
            assertTrue(colors.size > 5, "render looks blank: only ${colors.size} sampled colours")
        } finally {
            scene.close()
        }
    }
}

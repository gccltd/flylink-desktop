package poc.cmp

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat

class DesktopRenderTest {
    /**
     * Headless offscreen render of the shared Composable via Skiko
     * software rendering: proves the desktop runtime actually draws,
     * not just compiles. Writes PNG evidence + asserts non-blank pixels.
     */
    @Test
    fun headlessRenderProducesNonBlankPng() {
        val scene = ImageComposeScene(width = 800, height = 600, density = Density(1f)) {
            FlyLinkPocApp()
        }
        try {
            val image = scene.render()
            val data = image.encodeToData(EncodedImageFormat.PNG)
            assertTrue(data != null && data.size > 1000, "PNG encode failed or suspiciously small")

            // Sample pixels: background is dark (0xFF101418); text/controls
            // must introduce clearly different colours somewhere.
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
            println("POC_RENDER distinctSampledColors=${colors.size} pngBytes=${data!!.size}")
            assertTrue(colors.size > 10, "render looks blank: only ${colors.size} sampled colours")

            val out = File(System.getProperty("poc.evidenceDir", "build/poc-evidence"))
            out.mkdirs()
            File(out, "desktop-headless-render.png").writeBytes(data.bytes)
        } finally {
            scene.close()
        }
    }

    @Test
    fun desktopPlatformLabel() {
        assertTrue(platformLabel().startsWith("Desktop JVM"))
    }
}

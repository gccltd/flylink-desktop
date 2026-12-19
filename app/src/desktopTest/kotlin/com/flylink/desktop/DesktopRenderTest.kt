package com.flylink.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.flylink.shared.core.ConnectionState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat

class DesktopRenderTest {
    /**
     * Headless offscreen render of every concept V1.0 screen at the
     * concept window size (1120x744) via Skiko software rendering:
     * proves the desktop runtime actually draws each screen, not just
     * compiles. Asserts non-blank frames. When FLYLINK_UI_SHOTS points
     * at a directory, PNG evidence is written there (never into the
     * repository by default).
     */
    @Test
    fun headlessRenderProducesNonBlankFramesForAllScreens() {
        val shotsDir = System.getenv("FLYLINK_UI_SHOTS")?.let { File(it).apply { mkdirs() } }
        val cases: List<Pair<String, @androidx.compose.runtime.Composable () -> Unit>> = listOf(
            "login" to { FlyLinkApp(initialScreen = Screen.Login) },
            "register" to { FlyLinkApp(initialScreen = Screen.Register) },
            "verify" to { FlyLinkApp(initialScreen = Screen.VerifyEmail) },
            "reset" to { FlyLinkApp(initialScreen = Screen.ResetPassword) },
            "home" to { FlyLinkApp(initialScreen = Screen.Home) },
            "home-connected" to {
                FlyLinkApp(state = ConnectionState.Connected, buttonLabel = "断开", initialScreen = Screen.Home)
            },
            "home-failed" to {
                FlyLinkApp(state = ConnectionState.Failed("engine"), initialScreen = Screen.Home)
            },
            "nodes" to { FlyLinkApp(initialScreen = Screen.Nodes) },
            "account" to { FlyLinkApp(initialScreen = Screen.Account) },
            "settings" to { FlyLinkApp(initialScreen = Screen.Settings) },
            "no-plan" to { FlyLinkApp(initialScreen = Screen.NoPlan) },
        )
        for ((name, content) in cases) {
            val scene = ImageComposeScene(width = 1120, height = 744, density = Density(1f)) { content() }
            try {
                val image = scene.render()
                val data = image.encodeToData(EncodedImageFormat.PNG)
                assertTrue(data != null && data.size > 1000, "$name PNG encode failed or too small")
                shotsDir?.let { File(it, "$name.png").writeBytes(data.bytes) }

                val bitmap = org.jetbrains.skia.Bitmap()
                bitmap.allocPixels(image.imageInfo)
                assertTrue(image.readPixels(bitmap, 0, 0), "$name readPixels failed")
                val colors = HashSet<Int>()
                var y = 0
                while (y < 744) {
                    var x = 0
                    while (x < 1120) {
                        colors.add(bitmap.getColor(x, y))
                        x += 8
                    }
                    y += 8
                }
                assertTrue(colors.size > 8, "$name render looks blank: only ${colors.size} sampled colours")
            } finally {
                scene.close()
            }
        }
    }
}

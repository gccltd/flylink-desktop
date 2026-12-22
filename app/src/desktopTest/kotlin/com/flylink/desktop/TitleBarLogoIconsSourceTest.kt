package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Title-strip logo guard (Yi 2026-12-22): the Telegram /
 * official website / GitHub entries are logo-only buttons at
 * the top of the window, left of min/max/close — not a capsule
 * row at the bottom of the login form (or the account page).
 * Icons are the real brand marks; the website F is the
 * original cyan -> blue -> violet gradient BrandMark, never
 * the old blue tile with a white F. Visual proof is the CI
 * render set; this pins the source contract.
 */
class TitleBarLogoIconsSourceTest {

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
    fun threeLogosInTitleStripOnly() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        val main = source("src/desktopMain/kotlin/com/flylink/desktop/Main.kt")
        // Logo-only buttons, real destinations, labels kept as
        // accessibility descriptions.
        assertTrue("internal fun TitleBarOfficialIcons(" in app)
        assertTrue("FlinkLinks.Telegram" in app)
        assertTrue("FlinkLinks.Website" in app)
        assertTrue("FlinkLinks.GitHub" in app)
        assertTrue("contentDescription = label" in app)
        // Real marks: Telegram plane, GitHub octocat, original
        // gradient F via BrandMark.
        assertTrue("TelegramIcon(22)" in app)
        assertTrue("GitHubIcon(22)" in app)
        assertTrue("BrandMark(22)" in app)
        // Old bottom capsule row and blue-tile F are gone.
        assertFalse("OfficialCapsules" in app)
        assertFalse("CapsuleButton" in app)
        assertFalse("FlinkFIcon" in app)
        assertFalse("官方入口" in app)
        // Host places them after the drag area, before the
        // window controls, so clicks land and position is the
        // top-right of the window (Yi arrow 2026-12-22).
        val drag = main.indexOf("WindowDraggableArea")
        val icons = main.indexOf("TitleBarOfficialIcons(::openExternal)")
        val minimize = main.indexOf("WindowControlButton(tr(\"最小化\"")
        assertTrue(drag >= 0 && icons > drag && minimize > icons)
    }
}

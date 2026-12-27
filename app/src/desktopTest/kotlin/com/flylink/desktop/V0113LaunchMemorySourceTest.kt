package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * v0.1.13 launch + memory contract (Yi 2026-12-23):
 * manual MSI install and capsule update both end with the main
 * window open foreground as the ordinary user; silent installs
 * launch only for the update watchdog's msiexec (v0.2.11: the
 * watchdog's own relaunch path was wrong, so the MSI commit
 * action gates on [UILevel] + fresh installing status), CI
 * /quiet never launches; heap capped, tray-hidden animation and
 * timers stop, page art released, font subset, sky slimmed.
 * Source-level pins, same style as the other *SourceTest files;
 * the Go helper behaviour is unit-tested in windows/helper.
 */
class V0113LaunchMemorySourceTest {

    private fun repoFile(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    private fun source(rel: String): String =
        repoFile(rel).readText().replace("\r\n", "\n")

    @Test
    fun versionIs0116Everywhere() {
        assertEquals("0.1.17", FlinkAppVersion)
        val gradle = source("app/build.gradle.kts")
        assertTrue(".orElse(\"0.1.17\")" in gradle)
    }

    @Test
    fun msiLaunchGuiGateInteractiveOrSilentUpdateOnly() {
        val msi = source("windows/ci/Build-Msi.ps1")
        // Default-on public property, =0 suppresses.
        assertTrue(
            "<Property Id=\"FLYLINK_LAUNCH_AFTER_INSTALL\" Secure=\"yes\" Value=\"1\" />" in msi,
        )
        // Commit action sequenced Before InstallFinalize (ICE77:
        // in-script actions must sit between InstallInitialize
        // and InstallFinalize); Execute="commit" still runs it
        // only on success, never rollback/uninstall, and a
        // failure never rolls the install back.
        assertTrue("Id=\"LaunchFlyLinkGui\"" in msi)
        assertTrue("Execute=\"commit\"" in msi)
        // [UILevel] is passed to the verb, which applies the
        // gate itself (interactive, or silent with a fresh
        // installing update status).
        assertTrue(
            "service launch-gui &quot;[INSTALLFOLDER]FlyLink.exe&quot; [UILevel]" in msi,
        )
        // NOT REMOVE + property: =0 suppresses any install;
        // the UILevel gate lives in the helper verb, not the
        // MSI condition, so a silent update can relaunch.
        assertTrue(
            "Before=\"InstallFinalize\">NOT REMOVE AND " +
                "FLYLINK_LAUNCH_AFTER_INSTALL&lt;&gt;\"0\"</Custom>" in msi,
        )
        val gate = source(
            "windows/helper/cmd/flylink-engine/launch_gui.go",
        )
        assertTrue("shouldLaunchGuiAfterInstall" in gate)
        assertTrue("uiLevel > 2" in gate)
        assertTrue("st.State != \"installing\"" in gate)
        // Helper verb targets the interactive ordinary user.
        val launch = source(
            "windows/helper/cmd/flylink-engine/launch_gui_windows.go",
        )
        assertTrue("WTSQueryUserToken" in launch)
        assertTrue("CreateProcessAsUser" in launch)
        assertTrue("winsta0\\default" in launch)
        // CI quiet installs suppress explicitly.
        val ci = source(".github/workflows/ci.yml")
        assertTrue("FLYLINK_LAUNCH_AFTER_INSTALL=0" in ci)
    }

    @Test
    fun capsuleUpdateRequestsRelaunchToForeground() {
        val checker = source(
            "app/src/desktopMain/kotlin/com/flylink/desktop/UpdateChecker.kt",
        )
        // Both launch paths (ShellExecute + PowerShell fallback),
        // plus the explanatory comment: 3 mentions total.
        assertEquals(
            3,
            checker.split("FLYLINK_LAUNCH_AFTER_INSTALL=1").size - 1,
            "capsule params must request relaunch on both paths",
        )
        // App raises itself on first show after installer launch.
        val main = source(
            "app/src/desktopMain/kotlin/com/flylink/desktop/Main.kt",
        )
        assertTrue("window.isAlwaysOnTop = true" in main)
        assertTrue("window.toFront()" in main)
    }

    @Test
    fun heapIsCappedInPackaging() {
        val gradle = source("app/build.gradle.kts")
        for (arg in listOf(
            // v0.1.17 superseded the v0.1.13 heap-only cap.
            "-Xms16m", "-Xmx192m", "-XX:+UseSerialGC",
            "-XX:+UseStringDeduplication",
            "-Dskiko.gpu.resourceCacheLimit=33554432",
        )) {
            assertTrue("\"$arg\"" in gradle, "$arg missing")
        }
    }

    @Test
    fun trayHiddenStopsAnimationTimersAndSkyDraw() {
        val app = source("app/src/commonMain/kotlin/com/flylink/desktop/App.kt")
        assertTrue("windowVisible: Boolean = true" in app)
        assertTrue("animationsActive = windowVisible" in app)
        assertTrue(
            "HomeAtlasBackground(Modifier.fillMaxSize(), animate = animationsActive)" in app,
        )
        assertTrue("if (skyArt != null && windowVisible)" in app)
        // Timestamp timers, tick only while visible.
        assertTrue("TimeSource.Monotonic.markNow()" in app)
        assertTrue("if (!windowVisible) return@LaunchedEffect" in app)
        val main = source(
            "app/src/desktopMain/kotlin/com/flylink/desktop/Main.kt",
        )
        assertTrue("windowVisible = windowVisible" in main)
        assertTrue("if (!trayPopupVisible) return@LaunchedEffect" in main)
        // Page-scoped art release.
        assertTrue("onScreenChanged = ::onScreenChanged" in main)
        assertTrue("shieldArt = null" in main)
    }

    @Test
    fun bundledAssetsAreSlimmed() {
        // Font subset: was 17,773,132 bytes full VF.
        val font = repoFile(
            "app/src/desktopMain/resources/font/NotoSansSC-VF.ttf",
        )
        assertTrue(
            font.length() < 3_000_000,
            "font subset regressed: ${font.length()} bytes",
        )
        // Sky: was 1,327,174-byte PNG, now a same-size JPEG;
        // unused atlas.jpg is gone.
        val sky = repoFile("app/src/desktopMain/resources/art/sky.jpg")
        assertTrue(sky.length() < 200_000, "sky.jpg ${sky.length()}")
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        var artDir: File? = null
        while (dir != null && artDir == null) {
            val candidate = File(dir, "app/src/desktopMain/resources/art")
            if (candidate.isDirectory) artDir = candidate
            dir = dir.parentFile
        }
        val names = artDir!!.listFiles()!!.map { it.name }.toSet()
        assertTrue("sky.png" !in names && "atlas.jpg" !in names, "$names")
        // Font fallback chain for out-of-subset glyphs.
        val family = source(
            "app/src/desktopMain/kotlin/com/flylink/desktop/FlinkFontFamily.kt",
        )
        assertTrue("systemFontFaces()" in family)
        assertTrue("readBytes()" !in family)
    }

    @Test
    fun serviceLogIsCapped() {
        val log = source(
            "windows/helper/cmd/flylink-engine/service_log.go",
        )
        assertTrue("serviceLogMaxBytes = 1 << 20" in log)
        assertTrue("rotateServiceLog" in log)
        val proc = source("windows/helper/internal/engine/proc.go")
        assertTrue("maxMihomoLogLine = 8 << 10" in proc)
    }
}

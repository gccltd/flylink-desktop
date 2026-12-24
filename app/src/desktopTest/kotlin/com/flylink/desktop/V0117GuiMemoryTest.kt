package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * v0.1.17 GUI memory (Yi measured 839.4 MB in Task Manager):
 * every JVM pool capped, Skiko GPU cache capped, packaged
 * FlyLink.cfg asserted in CI + release, Atlas static layer
 * cached and frame-throttled, tray hide disposes the window
 * scene and drops page art.
 */
class V0117GuiMemoryTest {
    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"), File("../$path"))
        return candidates.first { it.isFile }.readText()
    }

    @Test
    fun versionAndJvmCaps() {
        assertEquals("0.1.17", FlinkAppVersion)
        val gradle = source("build.gradle.kts")
        assertTrue(".orElse(\"0.1.17\")" in gradle)
        for (opt in listOf(
            "-Xms16m", "-Xmx192m", "-Xss512k", "-XX:+UseSerialGC",
            "-XX:MaxMetaspaceSize=96m", "-XX:ReservedCodeCacheSize=64m",
            "-XX:MaxDirectMemorySize=64m", "-XX:TieredStopAtLevel=1",
            "-Dskiko.gpu.resourceCacheLimit=33554432",
        )) {
            assertTrue(opt in gradle, "missing JVM cap $opt")
        }
        assertTrue("-Xmx384m" !in gradle)
    }

    @Test
    fun packagedCfgAssertedAndMemoryMeasured() {
        // v0.2.0: release builds the WinUI shell, not Compose;
        // FlyLink.cfg caps stay asserted on installed Compose
        // packages below, release asserts the WinUI build.
        val release = source("../.github/workflows/release.yml")
        assertTrue("Build WinUI shell" in release)
        assertTrue("FlinkVPN.WinUI.csproj" in release)
        val installed = source("../windows/ci/Test-InstalledApp.ps1")
        assertTrue("CFG-MEMORY-OK" in installed)
        assertTrue("GUI-MEMORY-OK" in installed)
        assertTrue("250MB budget" in installed)
    }

    @Test
    fun atlasStaticCacheAndThrottle() {
        val atlas = source(
            "src/commonMain/kotlin/com/flylink/desktop/HomeAtlasCanvas.kt",
        )
        assertTrue("staticCache" in atlas)
        assertTrue("drawImage(staticBitmap)" in atlas)
        assertTrue("delay(50L)" in atlas)
        assertTrue("drawOrbitEllipses" in atlas)
    }

    @Test
    fun trayHideDisposesWindowScene() {
        val main = source(
            "src/desktopMain/kotlin/com/flylink/desktop/Main.kt",
        )
        assertTrue("if (windowVisible) Window(" in main)
        assertTrue("shieldArt = null" in main)
        assertTrue("mailArt = null" in main)
    }
}

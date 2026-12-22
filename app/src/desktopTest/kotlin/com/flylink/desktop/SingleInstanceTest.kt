package com.flylink.desktop

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Single-instance contract (Yi 2026-12-22): a repeat launch must
 * wake the existing window and exit, never open a second window /
 * tray icon / engine controller. These run the real lock + loopback
 * wake channel; the installed-app CI script and the lucky run prove
 * the same against the packaged FlyLink.exe.
 */
class SingleInstanceTest {

    private fun tempDir(): File =
        Files.createTempDirectory("flylink-single-instance-test").toFile()

    private fun primary(result: SingleInstance.Result): SingleInstance {
        assertTrue(result is SingleInstance.Result.Primary, "expected Primary, got $result")
        return (result as SingleInstance.Result.Primary).instance
    }

    @Test
    fun secondLaunchWakesPrimaryInsteadOfBecomingSecondInstance() {
        val dir = tempDir()
        val first = primary(SingleInstance.acquire("production", dir))
        try {
            val wakes = AtomicInteger(0)
            val latch = CountDownLatch(1)
            first.setWakeHandler {
                wakes.incrementAndGet()
                latch.countDown()
            }
            val second = SingleInstance.acquire("production", dir)
            assertTrue(second is SingleInstance.Result.Secondary, "got $second")
            assertTrue(
                (second as SingleInstance.Result.Secondary).woke,
                "second launch must wake the primary",
            )
            assertTrue(latch.await(5, TimeUnit.SECONDS), "wake handler not called")
            assertEquals(1, wakes.get())
        } finally {
            first.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun wakeBeforeHandlerRegistrationIsDeliveredOnce() {
        val dir = tempDir()
        val first = primary(SingleInstance.acquire("production", dir))
        try {
            // Second launch lands while the primary is still
            // starting (no window/handler yet): not lost.
            val second = SingleInstance.acquire("production", dir)
            assertTrue(second is SingleInstance.Result.Secondary && second.woke)
            val wakes = AtomicInteger(0)
            first.setWakeHandler { wakes.incrementAndGet() }
            assertEquals(1, wakes.get())
        } finally {
            first.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun afterPrimaryExitsNextLaunchBecomesPrimary() {
        val dir = tempDir()
        val first = primary(SingleInstance.acquire("production", dir))
        first.close()
        val next = primary(SingleInstance.acquire("production", dir))
        try {
            // And the new primary is itself guarded.
            val second = SingleInstance.acquire("production", dir)
            assertTrue(second is SingleInstance.Result.Secondary)
        } finally {
            next.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun isolatedAndProductionInstancesDoNotBlockEachOther() {
        val dir = tempDir()
        val production = primary(SingleInstance.acquire("production", dir))
        val isolated = primary(SingleInstance.acquire("isolated-test", dir))
        try {
            val secondProduction = SingleInstance.acquire("production", dir)
            assertTrue(secondProduction is SingleInstance.Result.Secondary)
        } finally {
            production.close()
            isolated.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun staleEndpointFromCrashedRunDoesNotBlockNextLaunch() {
        val dir = tempDir()
        try {
            // Endpoint left behind by a crashed run, nobody holding
            // the lock: next launch must become primary, not try to
            // wake a dead port forever.
            File(dir, "single-instance-production.endpoint")
                .writeText("9 stale-token\n")
            val instance = primary(SingleInstance.acquire("production", dir))
            instance.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mainWiresGuardBeforeWindowAndOpenMainUnminimizes() {
        val main = source("src/desktopMain/kotlin/com/flylink/desktop/Main.kt")
        val acquireAt = main.indexOf("SingleInstance.acquire")
        val applicationAt = main.indexOf("application {")
        assertTrue(acquireAt in 0 until applicationAt, "guard must run before application{}")
        // Tray double-click / menu / popup / second-launch wake all
        // share openMain, which must un-hide AND un-minimize.
        assertTrue("onDoubleClick = {" in main && "openMain()" in main)
        assertTrue("mainWindowState.isMinimized = false" in main)
        assertTrue("setWakeHandler" in main)
    }

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText()
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText()
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }
}

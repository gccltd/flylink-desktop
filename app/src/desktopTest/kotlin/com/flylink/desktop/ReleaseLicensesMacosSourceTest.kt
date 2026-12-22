package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Formal batch 1C guard: macOS DMG test package + bundled
 * licenses/SBOM on both desktop packages.
 *
 * The macOS package is a Compose Desktop jpackage DMG built in CI,
 * unsigned and not notarized (no Developer ID CA signing in this
 * batch), with no PacketTunnel/engine inside. Both packages must
 * carry the full license set (GPL-3.0, Wintun, Lucide ISC/MIT,
 * Noto Sans SC OFL, notices) plus a generated SPDX SBOM, verified
 * in CI inside the built bundle/install dir.
 */
class ReleaseLicensesMacosSourceTest {

    private fun repoFile(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    private fun source(rel: String): String = repoFile(rel).readText()

    @Test
    fun releaseLicensesCarryFullSetAndMatchDocsCopies() {
        val expected = mapOf(
            "GPL-3.0.txt" to "GNU GENERAL PUBLIC LICENSE",
            "Wintun-LICENSE.txt" to "Wintun",
            "LUCIDE-LICENSE.txt" to "ISC License",
            "NOTO-SANS-SC-OFL.txt" to "SIL OPEN FONT LICENSE",
            "THIRD_PARTY_NOTICES.txt" to "third-party notices",
        )
        for ((name, marker) in expected) {
            val f = repoFile("release/licenses/$name")
            assertTrue(f.length() > 0, "release/licenses/$name empty")
            assertTrue(marker in f.readText(), "release/licenses/$name missing $marker")
        }
        // Lucide/Noto release copies must not drift from docs/licenses.
        assertEquals(
            source("docs/licenses/LUCIDE-LICENSE.txt"),
            source("release/licenses/LUCIDE-LICENSE.txt"),
        )
        assertEquals(
            source("docs/licenses/NOTO-SANS-SC-OFL.txt"),
            source("release/licenses/NOTO-SANS-SC-OFL.txt"),
        )
        val notices = source("release/licenses/THIRD_PARTY_NOTICES.txt")
        for (marker in listOf("Mihomo", "Wintun", "Lucide", "Noto Sans SC", "OFL")) {
            assertTrue(marker in notices, "notices missing $marker")
        }
        // Honest platform note: Windows engine binaries are not in
        // the macOS package even though their texts are carried.
        assertTrue("does" in notices && "not bundle mihomo.exe" in notices)
    }

    @Test
    fun windowsPackageStagesLucideAndNotoWithSbom() {
        val stage = source("windows/ci/Stage-Engine.ps1")
        for (marker in listOf(
            "LUCIDE-LICENSE.txt", "NOTO-SANS-SC-OFL.txt",
            "GPL-3.0.txt", "Wintun-LICENSE.txt", "THIRD_PARTY_NOTICES.txt",
            "lucide-icons", "noto-sans-sc", "OFL-1.1", "ISC AND MIT",
            "sbom.spdx.json", "SBOM-OK",
        )) {
            assertTrue(marker in stage, "Stage-Engine.ps1 missing $marker")
        }
        val ci = source(".github/workflows/ci.yml")
        // Installed-MSI verification must check the full set.
        assertTrue(
            "\"LUCIDE-LICENSE.txt\", \"NOTO-SANS-SC-OFL.txt\"" in ci,
            "windows-msi install check missing Lucide/Noto",
        )
    }

    @Test
    fun macosDmgJobBuildsAndVerifiesBundle() {
        val gradle = source("app/build.gradle.kts")
        assertTrue("TargetFormat.Dmg" in gradle)
        assertTrue("macOS {" in gradle)
        assertTrue("bundleID = \"com.flinkvpn.desktop\"" in gradle)

        val stage = source("macos/ci/stage-licenses.sh")
        for (marker in listOf(
            "GPL-3.0.txt", "Wintun-LICENSE.txt", "LUCIDE-LICENSE.txt",
            "NOTO-SANS-SC-OFL.txt", "THIRD_PARTY_NOTICES.txt",
            "sbom.spdx.json", "SPDX-2.3", "lucide-icons", "noto-sans-sc",
            "macos-arm64", "macos-x64",
        )) {
            assertTrue(marker in stage, "stage-licenses.sh missing $marker")
        }

        val verify = source("macos/ci/verify-bundle.sh")
        for (marker in listOf(
            "CFBundleIdentifier", "com.flinkvpn.desktop",
            "sbom.spdx.json", "LUCIDE-LICENSE.txt", "NOTO-SANS-SC-OFL.txt",
            "VERIFY-MACOS-BUNDLE-OK",
        )) {
            assertTrue(marker in verify, "verify-bundle.sh missing $marker")
        }

        val ci = source(".github/workflows/ci.yml")
        for (marker in listOf(
            "macos-dmg:", "runs-on: macos-latest", "packageDmg",
            "macos/ci/stage-licenses.sh", "macos/ci/verify-bundle.sh",
            "hdiutil attach", "flylink-macos-dmg-test",
        )) {
            assertTrue(marker in ci, "ci.yml missing $marker")
        }
        // No CA signing / notarization in this batch, stated honestly.
        assertTrue("not notarized" in ci)
        assertTrue("notarytool" !in ci, "notarization must not sneak in")
        assertTrue("codesign --sign" !in ci, "CA signing must not sneak in")

        val readme = source("macos/README.md")
        assertTrue("packageDmg" in readme)
        assertTrue("不做公证" in readme)
    }
}

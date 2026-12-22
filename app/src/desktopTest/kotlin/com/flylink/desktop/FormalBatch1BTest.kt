package com.flylink.desktop

import androidx.compose.ui.graphics.Color
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Formal batch 1B guards: real GitHub releases update check
 * (newer / latest / no release yet / failure — never a fake
 * "latest", never auto-download) and theme system/light/dark
 * (persisted, OS-detected, dark tokens swap without touching
 * the shipped true-black light palette).
 */
class FormalBatch1BTest {

    @Test
    fun versionCompareHandlesTagsAndPadding() {
        assertTrue(compareVersions("v0.2.0", "0.1.0") > 0)
        assertTrue(compareVersions("0.1.0", "0.2.0") < 0)
        assertEquals(0, compareVersions("v0.1.0", "0.1"))
        assertEquals(0, compareVersions("0.1.0", "0.1.0"))
        assertTrue(compareVersions("1.0.0", "0.9.9") > 0)
        assertTrue(compareVersions("0.1.1-beta", "0.1.0") > 0)
    }

    @Test
    fun tagResultIsHonest() {
        val available = updateResultForTag(
            "0.1.0", "v0.2.0",
            "https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.0",
        )
        assertEquals(
            UpdateCheckResult.Available(
                "0.2.0",
                "https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.0",
            ),
            available,
        )
        assertEquals(
            UpdateCheckResult.UpToDate,
            updateResultForTag("0.1.0", "v0.1.0", null),
        )
        assertTrue(
            updateResultForTag("0.1.0", null, null)
                is UpdateCheckResult.Failed,
        )
    }

    @Test
    fun checkerMapsHttpOutcomesWithoutFakingLatest() = runBlocking {
        fun checker(fetch: suspend () -> Pair<Int, String>) =
            UpdateChecker(currentVersion = "0.1.0", fetch = fetch)
        // No release published yet: GitHub answers 404.
        assertEquals(
            UpdateCheckResult.NoRelease,
            checker { 404 to """{"message":"Not Found"}""" }.check(),
        )
        assertEquals(
            UpdateCheckResult.Available(
                "0.3.0",
                "https://github.com/gccltd/flylink-desktop/releases/tag/v0.3.0",
            ),
            checker {
                200 to """{"tag_name":"v0.3.0","html_url":"https://github.com/gccltd/flylink-desktop/releases/tag/v0.3.0"}"""
            }.check(),
        )
        assertEquals(
            UpdateCheckResult.UpToDate,
            checker { 200 to """{"tag_name":"v0.1.0"}""" }.check(),
        )
        assertTrue(
            checker { 500 to "boom" }.check()
                is UpdateCheckResult.Failed,
        )
        assertTrue(
            checker { throw RuntimeException("offline") }.check()
                is UpdateCheckResult.Failed,
        )
    }

    @Test
    fun themeResolutionAndFieldChange() {
        assertTrue(UiTheme.System.resolvesDark(systemDark = true))
        assertFalse(UiTheme.System.resolvesDark(systemDark = false))
        assertFalse(UiTheme.Light.resolvesDark(systemDark = true))
        assertTrue(UiTheme.Dark.resolvesDark(systemDark = false))
        assertEquals(UiTheme.System, UiSettings().theme)
        assertEquals(
            SettingsField.Theme,
            settingsFieldChanged(
                UiSettings(),
                UiSettings(theme = UiTheme.Dark),
            ),
        )
    }

    @Test
    fun themePersistsAndCorruptValueFallsBackToSystem() {
        val dir = Files.createTempDirectory("flylink-theme-test").toFile()
        try {
            val file = File(dir, "settings.properties")
            for (theme in UiTheme.entries) {
                assertTrue(SettingsStore(file).save(UiSettings(theme = theme)))
                assertEquals(theme, SettingsStore(file).load().theme)
            }
            file.writeText("theme=purple\n")
            assertEquals(UiTheme.System, SettingsStore(file).load().theme)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun systemDarkDetectionPerOs() {
        // Windows AppsUseLightTheme: 0 dark, 1 light, missing light.
        assertTrue(
            detectSystemDark(
                osName = "Windows 11", env = emptyMap(),
                registryValue = { _, name ->
                    if (name == "AppsUseLightTheme") "0x0" else null
                },
                commandOutput = { null },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Windows 11", env = emptyMap(),
                registryValue = { _, _ -> "0x1" },
                commandOutput = { null },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Windows 11", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { null },
            ),
        )
        // macOS AppleInterfaceStyle.
        assertTrue(
            detectSystemDark(
                osName = "Mac OS X", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { "Dark\n" },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Mac OS X", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { null },
            ),
        )
        // Linux GNOME color-scheme, then gtk-theme fallback.
        assertTrue(
            detectSystemDark(
                osName = "Linux", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { cmd ->
                    if ("color-scheme" in cmd) "'prefer-dark'" else null
                },
            ),
        )
        assertTrue(
            detectSystemDark(
                osName = "Linux", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { cmd ->
                    if ("gtk-theme" in cmd) "'Yaru-dark'" else null
                },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Linux", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { "'prefer-light'" },
            ),
        )
        // Acceptance override wins on every OS.
        assertTrue(
            detectSystemDark(
                osName = "Windows 11",
                env = mapOf("FLYLINK_THEME" to "dark"),
                registryValue = { _, _ -> "0x1" },
                commandOutput = { null },
            ),
        )
    }

    @Test
    fun darkTokensSwapAndLightStaysTrueBlack() {
        try {
            FlinkColors.applyDark(false)
            assertEquals(Color(0xFF111111), FlinkColors.Ink)
            assertEquals(Color(0xFF222222), FlinkColors.Secondary)
            assertEquals(Color.White, FlinkColors.Surface)
            assertEquals(Color(0xFFF2F6FC), FlinkColors.PageBg)
            assertEquals(Color(0xFF111111), FlinkType.Body.color)

            FlinkColors.applyDark(true)
            assertTrue(FlinkColors.isDark)
            assertEquals(Color(0xFFF2F6FC), FlinkColors.Ink)
            assertEquals(Color(0xFF111C2E), FlinkColors.Surface)
            assertEquals(Color(0xFF0B1220), FlinkColors.PageBg)
            // Type tokens follow the palette, not a captured black.
            assertEquals(FlinkColors.Ink, FlinkType.Body.color)
            // Brand/status identity survives both themes.
            assertEquals(Color(0xFF155CFF), FlinkColors.Brand)
            assertEquals(Color(0xFF0BB07B), FlinkColors.Connected)
        } finally {
            FlinkColors.applyDark(false)
        }
        assertEquals(Color(0xFF111111), FlinkColors.Ink)
    }

    @Test
    fun updateCheckReallyTargetsGithubReleasesAndNeverDownloads() {
        val checker = mainSource("UpdateChecker.kt")
        assertTrue(
            "api.github.com/repos/gccltd/flylink-desktop/releases/latest"
                in checker,
        )
        // Check-only: no file writing / installer execution.
        for (banned in listOf(
            "ProcessBuilder", "Files.write", "FileOutputStream",
            "Desktop.getDesktop().open",
        )) {
            assertFalse(banned in checker, "update check must not: $banned")
        }
        val app = mainSource("App.kt")
        // Settings offers all three theme choices.
        for (label in listOf("跟随系统", "浅色", "深色")) {
            assertTrue(label in app, "theme option missing: $label")
        }
        assertFalse("当前版本只有浅色主题" in app)
        assertFalse("更新通过安装包发布，请从官网下载最新版" in app)
    }

    private fun mainSource(name: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            for (base in listOf(File(dir, "app/src"), File(dir, "src"))) {
                if (File(base, "commonMain").isDirectory) {
                    val found = listOf("commonMain", "desktopMain")
                        .map { File(base, it) }
                        .filter { it.isDirectory }
                        .flatMap { it.walkTopDown() }
                        .firstOrNull { it.name == name }
                    if (found != null) return found.readText()
                }
            }
            dir = dir.parentFile
        }
        error("could not locate $name")
    }
}

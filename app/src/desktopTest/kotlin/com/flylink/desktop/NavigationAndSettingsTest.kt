package com.flylink.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Interaction logic behind the PR #6 fixes: auth screens are never a
 * dead end, settings persist, and window close follows the setting.
 * These cover the pure logic; Compose wiring is covered by
 * [DesktopRenderTest] renders and manual Windows acceptance.
 */
class NavigationAndSettingsTest {

    @Test
    fun loginFromHomeBackReturnsHome() {
        val nav = NavState(Screen.Home).navigate(Screen.Login)
        assertEquals(Screen.Login, nav.current)
        assertEquals(Screen.Home, nav.back().current)
    }

    @Test
    fun authToAuthKeepsOriginalReturnTarget() {
        // Home -> 登录 -> 注册 -> 重置 -> 返回 must land back on Home,
        // not bounce around the auth loop.
        val nav = NavState(Screen.Home)
            .navigate(Screen.Login)
            .navigate(Screen.Register)
            .navigate(Screen.ResetPassword)
        assertEquals(Screen.ResetPassword, nav.current)
        assertEquals(Screen.Home, nav.back().current)
    }

    @Test
    fun loginFromNodesReturnsToNodes() {
        val nav = NavState(Screen.Nodes).navigate(Screen.Login).navigate(Screen.Register)
        assertEquals(Screen.Nodes, nav.back().current)
    }

    @Test
    fun mainToMainAndBackIsNoOp() {
        val nav = NavState(Screen.Home).navigate(Screen.Settings)
        assertEquals(Screen.Settings, nav.current)
        assertEquals(Screen.Settings, nav.back().current)
    }

    @Test
    fun startingOnAuthBackGoesHome() {
        assertEquals(Screen.Home, NavState(Screen.Login).back().current)
    }

    @Test
    fun settingsRoundTripThroughFile() {
        val dir = Files.createTempDirectory("flylink-settings-test").toFile()
        try {
            val file = File(dir, "nested/settings.properties")
            val store = SettingsStore(file)
            assertEquals(UiSettings(), store.load(), "missing file must give defaults")
            val changed = UiSettings(
                autoConnect = true, minimizeToTray = false,
                language = UiLanguage.En,
            )
            store.save(changed)
            assertEquals(changed, SettingsStore(file).load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptSettingsFallBackToDefaults() {
        val dir = Files.createTempDirectory("flylink-settings-test").toFile()
        try {
            val file = File(dir, "settings.properties")
            file.writeText("autoConnect=maybe\nminimizeToTray=perhaps\n")
            assertEquals(UiSettings(), SettingsStore(file).load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun closeActionFollowsSettingAndTrayAvailability() {
        assertEquals(CloseAction.HideToTray, closeAction(minimizeToTray = true, trayAvailable = true))
        assertEquals(CloseAction.Exit, closeAction(minimizeToTray = false, trayAvailable = true))
        // No tray icon to restore from: never hide into nowhere.
        assertEquals(CloseAction.Exit, closeAction(minimizeToTray = true, trayAvailable = false))
        assertEquals(CloseAction.Exit, closeAction(minimizeToTray = false, trayAvailable = false))
    }
}

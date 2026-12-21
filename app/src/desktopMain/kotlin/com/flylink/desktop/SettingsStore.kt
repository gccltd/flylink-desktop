package com.flylink.desktop

import java.io.File
import java.util.Properties

/**
 * Persists [UiSettings] on the host so switches survive restarts and
 * actually drive behaviour (tray close action, auto-connect probe).
 *
 * Plain properties file under the user's home; no account data, no
 * credentials. A missing or corrupt file falls back to defaults
 * instead of failing startup. Injectable file for tests.
 */
class SettingsStore(
    private val file: File = File(System.getProperty("user.home"), ".flylink/settings.properties"),
) {
    fun load(): UiSettings {
        if (!file.isFile) return UiSettings()
        val props = Properties()
        try {
            file.inputStream().use { props.load(it) }
        } catch (e: Exception) {
            return UiSettings()
        }
        val defaults = UiSettings()
        return UiSettings(
            autoConnect = props.getProperty(KEY_AUTO_CONNECT)?.toBooleanStrictOrNull()
                ?: defaults.autoConnect,
            minimizeToTray = props.getProperty(KEY_MINIMIZE_TO_TRAY)?.toBooleanStrictOrNull()
                ?: defaults.minimizeToTray,
            language = when (props.getProperty(KEY_LANGUAGE)) {
                "en" -> UiLanguage.En
                "zh" -> UiLanguage.Zh
                else -> defaults.language
            },
        )
    }

    fun save(settings: UiSettings) {
        val props = Properties()
        props.setProperty(KEY_AUTO_CONNECT, settings.autoConnect.toString())
        props.setProperty(KEY_MINIMIZE_TO_TRAY, settings.minimizeToTray.toString())
        props.setProperty(
            KEY_LANGUAGE,
            if (settings.language == UiLanguage.En) "en" else "zh",
        )
        try {
            file.parentFile?.mkdirs()
            file.outputStream().use { props.store(it, "FlinkVPN desktop settings") }
        } catch (e: Exception) {
            // A failed save must not crash the UI; the in-memory value
            // still applies for this session.
        }
    }

    private companion object {
        const val KEY_AUTO_CONNECT = "autoConnect"
        const val KEY_MINIMIZE_TO_TRAY = "minimizeToTray"
        const val KEY_LANGUAGE = "language"
    }
}

/** What closing the main window does, decided by the real setting. */
enum class CloseAction { HideToTray, Exit }

/**
 * Hide only when the user asked for tray behaviour AND a tray icon
 * actually exists to restore from; otherwise exit, so the window can
 * never vanish with no way back. Pure logic, unit-tested.
 */
fun closeAction(minimizeToTray: Boolean, trayAvailable: Boolean): CloseAction =
    if (minimizeToTray && trayAvailable) CloseAction.HideToTray else CloseAction.Exit

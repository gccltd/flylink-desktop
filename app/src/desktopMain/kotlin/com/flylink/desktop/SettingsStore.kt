package com.flylink.desktop

import com.flylink.shared.core.routing.SplitSettingsCodec
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
            launchAtStartup = props.getProperty(KEY_LAUNCH_AT_STARTUP)?.toBooleanStrictOrNull()
                ?: defaults.launchAtStartup,
            killSwitch = props.getProperty(KEY_KILL_SWITCH)?.toBooleanStrictOrNull()
                ?: defaults.killSwitch,
            autoConnect = props.getProperty(KEY_AUTO_CONNECT)?.toBooleanStrictOrNull()
                ?: defaults.autoConnect,
            minimizeToTray = props.getProperty(KEY_MINIMIZE_TO_TRAY)?.toBooleanStrictOrNull()
                ?: defaults.minimizeToTray,
            language = when (props.getProperty(KEY_LANGUAGE)) {
                "en" -> UiLanguage.En
                "zh" -> UiLanguage.Zh
                else -> defaults.language
            },
            // Split settings are the engine codec's versioned JSON;
            // a corrupt/unknown value falls back to auto defaults
            // instead of failing startup or guessing a mode.
            fontChoice = when (props.getProperty(KEY_FONT_SIZE)) {
                "large" -> UiFontSize.Large
                "standard" -> UiFontSize.Standard
                else -> defaults.fontChoice
            },
            autoUpdateCheck = props.getProperty(KEY_AUTO_UPDATE_CHECK)
                ?.toBooleanStrictOrNull() ?: defaults.autoUpdateCheck,
            theme = when (props.getProperty(KEY_THEME)) {
                "light" -> UiTheme.Light
                "dark" -> UiTheme.Dark
                "system" -> UiTheme.System
                else -> defaults.theme
            },
            split = props.getProperty(KEY_SPLIT)?.let { raw ->
                runCatching { SplitSettingsCodec.decode(raw) }.getOrNull()
            } ?: defaults.split,
        )
    }

    /**
     * Persist [settings]; returns true only after the new file is
     * in place. Writes go to a temp file in the same directory and
     * are moved over the target, so a failed/interrupted write
     * never leaves a half-written settings file behind. The UI
     * shows 已保存 only on true and rolls back on false.
     */
    fun save(settings: UiSettings): Boolean {
        val props = Properties()
        props.setProperty(KEY_LAUNCH_AT_STARTUP, settings.launchAtStartup.toString())
        props.setProperty(KEY_KILL_SWITCH, settings.killSwitch.toString())
        props.setProperty(KEY_AUTO_CONNECT, settings.autoConnect.toString())
        props.setProperty(KEY_MINIMIZE_TO_TRAY, settings.minimizeToTray.toString())
        props.setProperty(
            KEY_LANGUAGE,
            if (settings.language == UiLanguage.En) "en" else "zh",
        )
        props.setProperty(
            KEY_FONT_SIZE,
            if (settings.fontChoice == UiFontSize.Large) "large" else "standard",
        )
        props.setProperty(
            KEY_AUTO_UPDATE_CHECK, settings.autoUpdateCheck.toString(),
        )
        props.setProperty(
            KEY_THEME,
            when (settings.theme) {
                UiTheme.Light -> "light"
                UiTheme.Dark -> "dark"
                UiTheme.System -> "system"
            },
        )
        props.setProperty(KEY_SPLIT, SplitSettingsCodec.encode(settings.split))
        var temp: File? = null
        return try {
            val parent = file.absoluteFile.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                return false
            }
            temp = File(parent, file.name + ".tmp-" + System.nanoTime())
            temp.outputStream().use { props.store(it, "FlinkVPN desktop settings") }
            try {
                Files.move(
                    temp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            true
        } catch (e: Exception) {
            false
        } finally {
            temp?.takeIf { it.exists() }?.delete()
        }
    }

    private companion object {
        const val KEY_LAUNCH_AT_STARTUP = "launchAtStartup"
        const val KEY_KILL_SWITCH = "killSwitch"
        const val KEY_AUTO_CONNECT = "autoConnect"
        const val KEY_MINIMIZE_TO_TRAY = "minimizeToTray"
        const val KEY_LANGUAGE = "language"
        const val KEY_SPLIT = "splitSettings"
        const val KEY_FONT_SIZE = "fontSize"
        const val KEY_THEME = "theme"
        const val KEY_AUTO_UPDATE_CHECK = "autoUpdateCheck"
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

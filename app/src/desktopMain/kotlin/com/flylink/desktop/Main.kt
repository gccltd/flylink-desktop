package com.flylink.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import com.flylink.shared.core.label
import java.awt.Desktop
import java.net.URI
import org.jetbrains.skia.Image

/**
 * Desktop entry point (Windows/macOS/Linux JVM host).
 *
 * Window follows concept V1.0: 1120x744, left nav, tray shortcut.
 * On Windows the connect button drives the real Named Pipe IPC client
 * (hello + status receipts decide the displayed state). On other hosts
 * the engine bridge is not wired yet, so the button stays disabled
 * with an honest note instead of pretending to connect.
 *
 * Window lifecycle: the window, engine controller, UI snapshot and
 * settings all live at application scope. Hiding to the tray only
 * flips window visibility — composition is never disposed — so
 * restoring can never lose the connection state, the current page,
 * or form drafts. Closing follows the persisted minimize-to-tray
 * setting; with it off (or no tray icon), closing exits.
 */
private fun loadArt(path: String): ImageBitmap? = try {
    object {}.javaClass.getResourceAsStream(path)?.use { stream ->
        Image.makeFromEncoded(stream.readBytes()).toComposeImageBitmap()
    }
} catch (e: Exception) {
    null
}

private fun openExternal(url: String) {
    try {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
        }
    } catch (e: Exception) {
        // No browser available: stay in the client instead of crashing.
    }
}

fun main() = application {
    val trayState = rememberTrayState()
    var windowVisible by remember { mutableStateOf(true) }

    // Settings: loaded once, persisted on every change.
    val settingsStore = remember { SettingsStore() }
    var settings by remember { mutableStateOf(settingsStore.load()) }

    // Engine state lives here, not inside the Window, so hide/restore
    // never recreates the controller or resets the snapshot.
    var snapshot by remember {
        mutableStateOf(
            if (NamedPipeTransport.isWindows()) {
                UiSnapshot()
            } else {
                UiSnapshot(
                    note = "开发版：当前系统引擎接入中，账号、订阅与节点接入完成后开放连接。",
                    buttonEnabled = false,
                )
            },
        )
    }
    val controller = remember { EngineController(onSnapshot = { snapshot = it }) }

    // Auto-connect setting, honoured once at launch: contact the
    // engine and show its real receipt. This build still cannot
    // start the engine without account/grant wiring, so it never
    // fakes CONNECTED; it only surfaces the true state immediately.
    val autoConnectAtLaunch = remember { settings.autoConnect }
    LaunchedEffect(Unit) {
        if (autoConnectAtLaunch && NamedPipeTransport.isWindows()) {
            controller.onButtonClick()
        }
    }

    val trayIcon = remember { loadArt("/art/shield.jpg") }
    val atlasArt = remember { loadArt("/art/atlas.jpg") }
    val shieldArt = remember { loadArt("/art/shield.jpg") }
    val mailArt = remember { loadArt("/art/mail.jpg") }

    if (trayIcon != null) Tray(
        state = trayState,
        icon = BitmapPainter(trayIcon),
        tooltip = "FlinkVPN · ${snapshot.state.label()}",
        onAction = { windowVisible = true },
        menu = {
            // Shortcut panel: real status from the engine receipt and
            // the same connect/disconnect action as the main window.
            Item("状态：${snapshot.state.label()}", enabled = false, onClick = {})
            Item(
                snapshot.buttonLabel,
                enabled = snapshot.buttonEnabled,
                onClick = { controller.onButtonClick() },
            )
            Separator()
            Item("打开 FlinkVPN", onClick = { windowVisible = true })
            Item("隐藏到托盘", onClick = { windowVisible = false })
            Separator()
            Item("退出", onClick = ::exitApplication)
        },
    )

    Window(
        onCloseRequest = {
            when (closeAction(settings.minimizeToTray, trayAvailable = trayIcon != null)) {
                CloseAction.HideToTray -> windowVisible = false
                CloseAction.Exit -> exitApplication()
            }
        },
        title = "FlinkVPN",
        state = rememberWindowState(width = 1120.dp, height = 744.dp),
        visible = windowVisible,
    ) {
        FlyLinkApp(
            state = snapshot.state,
            note = snapshot.note,
            buttonLabel = snapshot.buttonLabel,
            buttonEnabled = snapshot.buttonEnabled,
            onButtonClick = { controller.onButtonClick() },
            settings = settings,
            onSettingsChange = {
                settings = it
                settingsStore.save(it)
            },
            onOpenExternal = ::openExternal,
            atlasArt = atlasArt,
            shieldArt = shieldArt,
            mailArt = mailArt,
        )
    }
}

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
import com.flylink.desktop.account.AccountController
import com.flylink.shared.core.label
import java.awt.Desktop
import java.net.URI
import org.jetbrains.skia.Image

/**
 * Desktop entry point (Windows/macOS/Linux JVM host).
 *
 * Integration of PR #6 (concept V1.0 window: 1120x744, left nav,
 * tray shortcut, persisted settings) with PR #7 (real account):
 * the account controller restores a remembered Cognito session
 * (DPAPI-backed on Windows, memory-only elsewhere) and the
 * subscription/node surface shows real server data. On Windows the
 * connect button drives the real Named Pipe IPC client (hello +
 * status receipts decide the displayed state); selecting a node
 * does not start the engine — grant/config staging (BE-GRANT-01)
 * is still blocked, so the UI never simulates a connection. On
 * other hosts the engine bridge is not wired yet, so the button
 * stays disabled with an honest note.
 *
 * Window lifecycle: the window, engine controller, account
 * controller, UI snapshots and settings all live at application
 * scope. Hiding to the tray only flips window visibility —
 * composition is never disposed — so restoring can never lose the
 * connection state, the signed-in session, the current page, or
 * form drafts. Closing follows the persisted minimize-to-tray
 * setting; with it off (or no tray icon), closing exits.
 */
private fun loadArt(path: String): ImageBitmap? = try {
    object {}.javaClass.getResourceAsStream(path)?.use { stream ->
        Image.makeFromEncoded(stream.readBytes()).toComposeImageBitmap()
    }
} catch (e: Exception) {
    null
}

/** Throws when no browser can be opened, so callers that surface
 * errors (Portal deep links) can show the URL to visit manually. */
private fun openExternalOrThrow(url: String) {
    if (Desktop.isDesktopSupported() &&
        Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
    ) {
        Desktop.getDesktop().browse(URI(url))
    } else {
        throw IllegalStateException("browse unsupported")
    }
}

private fun openExternal(url: String) {
    try {
        openExternalOrThrow(url)
    } catch (e: Exception) {
        // No browser available: stay in the client instead of crashing.
    }
}

fun main() {
    application {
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
                UiSnapshot(
                    note = "开发版：登录后可查看订阅与节点；" +
                        "引擎授权接入完成后开放连接。",
                )
            } else {
                UiSnapshot(
                    note = "开发版：当前系统引擎接入中；" +
                        "登录后可查看订阅与节点。",
                    buttonEnabled = false,
                )
            },
        )
    }
    val controller = remember { EngineController(onSnapshot = { snapshot = it }) }

    // Account state also lives at application scope: tray hide/restore
    // must not drop the session or re-run restore.
    var accountState by remember { mutableStateOf(AccountUiState()) }
    val accountController = remember {
        AccountController.create(
            openUrl = ::openExternalOrThrow,
            onState = { accountState = it },
        )
    }
    LaunchedEffect(Unit) { accountController.restore() }

    // Auto-connect setting, honoured once at launch: contact the
    // engine and show its real receipt. This build still cannot
    // start the engine without grant wiring (BE-GRANT-01), so it
    // never fakes CONNECTED; it only surfaces the true state.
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
            System.err.println(
                "FlyLink close requested: minimizeToTray=${settings.minimizeToTray} " +
                    "trayAvailable=${trayIcon != null}",
            )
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
            account = accountState,
            onLogin = accountController::login,
            onSubmitTotp = accountController::submitTotp,
            onCancelTotp = accountController::cancelTotp,
            onLogout = accountController::logout,
            onRestore = accountController::restore,
            onSync = accountController::sync,
            onSelectNode = accountController::selectNode,
            onToggleFavorite = accountController::toggleFavorite,
            onOpenPortal = accountController::openPortal,
        )
    }
}
    // exitApplication() closes windows and returns from application{},
    // but tray/AWT and HttpClient keep non-daemon threads alive, so the
    // process would linger with no window (found by installed-app CI
    // startup acceptance). Once the application scope has ended the
    // user asked to exit: terminate the process explicitly. Hiding to
    // tray never reaches here because application{} keeps running.
    System.err.println("FlyLink application scope ended; exiting process")
    kotlin.system.exitProcess(0)
}

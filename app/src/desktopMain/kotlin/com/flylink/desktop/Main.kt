package com.flylink.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.flylink.desktop.account.AccountController
import com.flylink.desktop.grant.CngDeviceKeyStore
import com.flylink.desktop.grant.ConnectIntent
import com.flylink.desktop.grant.FileDeviceIdStore
import com.flylink.desktop.grant.HttpGrantBackend
import com.flylink.shared.core.account.BackendConfigResult
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.parseBackendConfig
import java.awt.Desktop
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.net.URI
import kotlinx.coroutines.delay
import org.jetbrains.skia.Image

/**
 * Desktop entry point (Windows/macOS/Linux JVM host).
 *
 * Integration of PR #6 (concept V1.0 window: 1120x744, left nav,
 * tray shortcut, persisted settings) with PR #7 (real account):
 * the account controller restores a remembered Cognito session
 * (DPAPI-backed on Windows, memory-only elsewhere) and the
 * subscription/node surface shows real server data. On Windows the
 * connect button drives the BE-GRANT-01 chain (helper Challenge ->
 * device proof -> backend Grant + config projection -> chunked
 * staging -> engine.start; only a CONNECTED receipt shows 已连接);
 * selecting a node does not start the engine and the UI never
 * simulates a connection. On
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
    // Backend selection: production unless isolation was explicitly
    // opted into via FLYLINK_ISOLATED_* (see BackendConfig). A
    // misconfigured isolation blocks login/connect — it never falls
    // back to production silently.
    val (backendConfig, backendConfigError) =
        when (val result = parseBackendConfig(System.getenv())) {
            is BackendConfigResult.Ok -> result.config to null
            is BackendConfigResult.Invalid ->
                DesktopBackendConfig.production() to result.message
        }
    System.err.println(
        "FlyLink ${backendConfig.logLabel}" +
            (backendConfigError?.let { " CONFIG-ERROR: $it" } ?: ""),
    )
    application {
    var windowVisible by remember { mutableStateOf(true) }

    // Settings: loaded once, persisted on every change.
    val settingsStore = remember { SettingsStore() }
    var settings by remember { mutableStateOf(settingsStore.load()) }
    LanguageState.current = settings.language

    // Engine state lives here, not inside the Window, so hide/restore
    // never recreates the controller or resets the snapshot.
    var snapshot by remember {
        mutableStateOf(
            if (backendConfigError != null) {
                UiSnapshot(note = backendConfigError, buttonEnabled = false)
            } else if (NamedPipeTransport.isWindows()) {
                UiSnapshot(
                    note = (backendConfig.bannerLabel?.let { "$it。" } ?: "") +
                        tr("登录并选择节点后点连接。", "Sign in, pick a node, then tap Connect."),
                )
            } else {
                UiSnapshot(
                    note = tr(
                        "当前系统暂不支持连接；登录后可查看订阅与节点。",
                        "Connecting is not supported on this system yet; sign in to view your subscription and nodes.",
                    ),
                    buttonEnabled = false,
                )
            },
        )
    }

    // Account state also lives at application scope: tray hide/restore
    // must not drop the session or re-run restore.
    var accountState by remember {
        mutableStateOf(
            AccountUiState(
                backendBanner = backendConfigError
                    ?: backendConfig.bannerLabel,
            ),
        )
    }
    // Latest account snapshot for the engine intent, updated
    // synchronously on emit so select-then-connect in one click
    // reads the new selection, not the previous composition.
    val accountRef = remember { mutableStateOf(AccountUiState()) }
    val accountController = remember {
        AccountController.create(
            openUrl = ::openExternalOrThrow,
            onState = { accountState = it; accountRef.value = it },
            config = backendConfig,
            configError = backendConfigError,
        )
    }
    LaunchedEffect(Unit) { accountController.restore() }

    // BE-GRANT-01 connect chain (Windows only): backend Grant
    // application + CNG device key + live account intent. The intent
    // is read at click time on the engine thread so the token and the
    // selected node are current; selecting a node never starts the
    // engine by itself, and only a helper CONNECTED receipt can show
    // 已连接.
    val controller = remember {
        EngineController(
            connectDeps = if (NamedPipeTransport.isWindows() &&
                backendConfigError == null
            ) {
                GrantConnectDependencies(
                    backend = HttpGrantBackend(config = backendConfig),
                    deviceKey = CngDeviceKeyStore(),
                    // device_id cache namespaced per backend: an
                    // isolated registration must not be presented to
                    // production and vice versa.
                    deviceIdStore = FileDeviceIdStore(
                        File(
                            System.getProperty("user.home"),
                            if (backendConfig.isolated) {
                                ".flylink/device-" +
                                    "${backendConfig.storageNamespace}.properties"
                            } else {
                                ".flylink/device.properties"
                            },
                        ),
                    ),
                    intentProvider = {
                        val account = accountRef.value
                        val selectedId = account.nodePrefs?.selectedNodeId
                        val selected = account.nodes.firstOrNull { it.id == selectedId }
                        ConnectIntent(
                            accessToken = if (account.signedIn) {
                                accountController.accessTokenForDesktopGrant()
                            } else {
                                null
                            },
                            // Wire node_id (stable id / verbatim
                            // name), never the local fingerprint id
                            // used for selection memory.
                            nodeId = selected?.grantNodeId,
                            nodeName = selected?.name,
                        )
                    },
                )
            } else {
                null
            },
            onSnapshot = { snapshot = it },
        )
    }

    // Auto-connect setting, honoured once at launch: run the same
    // connect chain as a button click. It still never fakes
    // CONNECTED; only a helper receipt can show that.
    val autoConnectAtLaunch = remember { settings.autoConnect }
    LaunchedEffect(Unit) {
        if (autoConnectAtLaunch && NamedPipeTransport.isWindows()) {
            controller.onButtonClick()
        }
    }

    val atlasArt = remember { loadArt("/art/atlas.jpg") }
    val shieldArt = remember { loadArt("/art/shield.jpg") }
    val mailArt = remember { loadArt("/art/mail.jpg") }

    // Swing tray menu with an explicit CJK font (see TrayMenu.kt):
    // the Windows native AWT tray menu ignores setFont, so on a
    // non-Chinese Windows locale its Chinese labels were tofu.
    // Tray left-click popup card state. Focus-loss hides it; the
    // hide timestamp stops the same tray click that caused the
    // focus loss from immediately reopening it (toggle race).
    var trayPopupVisible by remember { mutableStateOf(false) }
    var trayPopupHiddenAtMs by remember { mutableStateOf(0L) }
    val trayPopupState = rememberWindowState(width = 380.dp, height = 580.dp)
    var navRequest by remember { mutableStateOf<Screen?>(null) }
    // Real session timer + connected-node capture for the popup,
    // same semantics as the home screen: count only while the
    // engine receipt says Connected, capture the node at that flip.
    var popupConnectedSeconds by remember { mutableStateOf(0L) }
    LaunchedEffect(snapshot.state) {
        popupConnectedSeconds = 0L
        if (snapshot.state == com.flylink.shared.core.ConnectionState.Connected) {
            while (true) {
                delay(1000L)
                popupConnectedSeconds += 1
            }
        }
    }
    var popupConnectedNodeId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(snapshot.state) {
        popupConnectedNodeId =
            if (snapshot.state == com.flylink.shared.core.ConnectionState.Connected) {
                accountRef.value.nodePrefs?.selectedNodeId
            } else {
                null
            }
    }
    fun hideTrayPopup() {
        if (trayPopupVisible) {
            trayPopupVisible = false
            trayPopupHiddenAtMs = System.currentTimeMillis()
        }
    }
    fun openMain(screen: Screen? = null) {
        hideTrayPopup()
        if (screen != null) navRequest = screen
        windowVisible = true
    }

    val trayAvailable = remember { systemTraySupported() }
    if (trayAvailable) FlyLinkTray(
        tooltip = "FlinkVPN${if (backendConfig.isolated) tr("（隔离模式）", " (isolated)") else ""} · ${snapshot.state.localizedLabel()}",
        statusLabel = tr("状态：", "Status: ") + snapshot.state.localizedLabel(),
        actionLabel = localizedButtonLabel(snapshot.buttonLabel),
        actionEnabled = snapshot.buttonEnabled,
        onAction = { controller.onButtonClick() },
        onOpen = { openMain() },
        onHide = { hideTrayPopup(); windowVisible = false },
        onExit = ::exitApplication,
        onLeftClick = { click ->
            if (trayPopupVisible) {
                hideTrayPopup()
            } else if (System.currentTimeMillis() - trayPopupHiddenAtMs > 350L) {
                val location = trayPopupWindowLocation(click, Dimension(380, 580))
                trayPopupState.position =
                    WindowPosition.Absolute(location.x.dp, location.y.dp)
                trayPopupVisible = true
            }
        },
        onDoubleClick = { openMain() },
        onRightClick = { hideTrayPopup() },
    )

    Window(
        onCloseRequest = {
            System.err.println(
                "FlyLink close requested: minimizeToTray=${settings.minimizeToTray} " +
                    "trayAvailable=$trayAvailable",
            )
            when (closeAction(settings.minimizeToTray, trayAvailable = trayAvailable)) {
                CloseAction.HideToTray -> windowVisible = false
                CloseAction.Exit -> exitApplication()
            }
        },
        title = if (backendConfig.isolated) tr("FlinkVPN（隔离模式）", "FlinkVPN (isolated)") else "FlinkVPN",
        state = rememberWindowState(width = 1120.dp, height = 744.dp),
        visible = windowVisible,
    ) {
        FlyLinkApp(
            state = snapshot.state,
            note = snapshot.note,
            buttonLabel = localizedButtonLabel(snapshot.buttonLabel),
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
            onUseNode = { controller.useSelectedNode() },
            onToggleFavorite = accountController::toggleFavorite,
            onOpenPortal = accountController::openPortal,
            navRequest = navRequest,
            onNavRequestConsumed = { navRequest = null },
        )
    }

    // Tray popup card: undecorated transparent always-on-top window
    // anchored above the tray icon (DPI-corrected logical click,
    // same placement math as the right-click menu). Clicking away
    // hides it; it never takes over the main window's composition.
    if (trayAvailable) Window(
        onCloseRequest = { hideTrayPopup() },
        title = "FlinkVPN",
        state = trayPopupState,
        visible = trayPopupVisible,
        undecorated = true,
        transparent = true,
        alwaysOnTop = true,
        resizable = false,
    ) {
        DisposableEffect(window) {
            val listener = object : WindowAdapter() {
                override fun windowLostFocus(e: WindowEvent) {
                    hideTrayPopup()
                }
            }
            window.addWindowFocusListener(listener)
            onDispose { window.removeWindowFocusListener(listener) }
        }
        LaunchedEffect(trayPopupVisible) {
            if (trayPopupVisible) {
                window.toFront()
                window.requestFocus()
            }
        }
        TrayPopupContent(
            state = snapshot.state,
            buttonLabel = localizedButtonLabel(snapshot.buttonLabel),
            buttonEnabled = snapshot.buttonEnabled,
            onPowerClick = { controller.onButtonClick() },
            connectedSeconds = popupConnectedSeconds,
            connectedNodeId = popupConnectedNodeId,
            account = accountState,
            onOpenMain = { openMain() },
            onOpenNodes = { openMain(Screen.Nodes) },
            onOpenSettings = { openMain(Screen.Settings) },
            onExit = ::exitApplication,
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

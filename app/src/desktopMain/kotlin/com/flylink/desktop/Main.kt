package com.flylink.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowScope
import androidx.compose.ui.window.WindowState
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
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** One custom title-bar control (min / max-restore / close) drawn
 * in the sky strip; close gets the Windows red hover. */
@Composable
private fun WindowControlButton(
    label: String,
    close: Boolean = false,
    onClick: () -> Unit,
    glyph: @Composable (Color) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // System caption size (Yi 2026-12-22, side-by-side with a
    // native Windows window at 200%: native buttons are 46
    // logical wide with 10 logical glyph ink; ours were 42
    // wide with 5-8 ink and read visibly smaller). 46 wide
    // hit area; hover wash keeps the rounder inset pill,
    // scaled up to 38x34 with 10dp corners.
    Box(
        Modifier.width(46.dp).fillMaxHeight()
            .hoverable(interaction)
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = 38.dp, height = 34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    when {
                        close && hovered -> Color(0xFFE81123)
                        hovered -> Color.White.copy(alpha = 0.55f)
                        else -> Color.Transparent
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            glyph(if (close && hovered) Color.White else FlinkColors.BodyDark)
        }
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
    // Single instance (see SingleInstance.kt): a repeat launch /
    // shortcut click wakes the already-running window and exits
    // here, before any window, tray icon, account restore or
    // auto-connect side effect. Production and isolated backends
    // keep separate instances, matching their separate storage.
    val singleInstance = when (
        val result = SingleInstance.acquire(backendConfig.storageNamespace)
    ) {
        is SingleInstance.Result.Primary -> result.instance
        is SingleInstance.Result.Secondary -> {
            System.err.println(
                "FlyLink already running; " +
                    if (result.woke) {
                        "existing window woken, this launch exits"
                    } else {
                        "could not wake it, this launch still exits " +
                            "(no second window)"
                    },
            )
            return
        }
        is SingleInstance.Result.Unguarded -> {
            System.err.println(
                "FlyLink single-instance guard unavailable: ${result.reason}; " +
                    "starting unguarded",
            )
            null
        }
    }
    application {
    var windowVisible by remember { mutableStateOf(true) }

    // Settings: loaded once, persisted on every change. Saves are
    // async with real feedback: 保存中… while the write is in
    // flight, 已保存 only after it succeeded, and on failure the
    // UI rolls back to the last successful value with a row-level
    // retry. Writes are serialised and latest-wins, so rapid
    // toggling can never let an older write/status overwrite the
    // newest choice.
    val settingsStore = remember { SettingsStore() }
    var settings by remember { mutableStateOf(settingsStore.load()) }
    var lastSavedSettings by remember { mutableStateOf(settings) }
    var settingsSaveUi by remember { mutableStateOf(SettingsSaveUi()) }
    var failedSettingsAttempt by remember { mutableStateOf<UiSettings?>(null) }
    val settingsSaveGate = remember { SettingsSaveGate() }
    val settingsSaveMutex = remember { Mutex() }
    val settingsSaveScope = remember {
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    val uiAccessibility = remember { detectUiAccessibility() }
    LanguageState.current = settings.language
    // Latest settings for the engine intent (split mode), updated
    // synchronously on change like accountRef below, so picking a
    // mode then connecting in one go reads the new mode.
    val settingsRef = remember { mutableStateOf(settings) }
    fun applySettingsChange(newSettings: UiSettings) {
        val token = settingsSaveGate.begin()
        settings = newSettings
        settingsRef.value = newSettings
        settingsSaveUi = SettingsSaveUi(SettingsSaveStatus.Saving)
        settingsSaveScope.launch {
            val saved = settingsSaveMutex.withLock {
                settingsStore.save(newSettings)
            }
            // Compose state updates land on the Swing EDT.
            javax.swing.SwingUtilities.invokeLater {
                if (!settingsSaveGate.isLatest(token)) return@invokeLater
                if (saved) {
                    lastSavedSettings = newSettings
                    failedSettingsAttempt = null
                    settingsSaveUi = SettingsSaveUi(SettingsSaveStatus.Saved)
                    settingsSaveScope.launch {
                        delay(1500L)
                        javax.swing.SwingUtilities.invokeLater {
                            if (settingsSaveGate.isLatest(token) &&
                                settingsSaveUi.status == SettingsSaveStatus.Saved
                            ) {
                                settingsSaveUi = SettingsSaveUi()
                            }
                        }
                    }
                } else {
                    val restored = lastSavedSettings
                    settings = restored
                    settingsRef.value = restored
                    failedSettingsAttempt = newSettings
                    settingsSaveUi = SettingsSaveUi(
                        SettingsSaveStatus.Failed,
                        settingsFieldChanged(restored, newSettings),
                    )
                }
            }
        }
    }

    // Engine state lives here, not inside the Window, so hide/restore
    // never recreates the controller or resets the snapshot.
    var snapshot by remember {
        mutableStateOf(
            if (backendConfigError != null) {
                // Account backend misconfigured; a subscription link
                // can still import and connect locally on Windows.
                UiSnapshot(
                    note = backendConfigError,
                    buttonEnabled = NamedPipeTransport.isWindows(),
                )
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
            connectDeps = if (NamedPipeTransport.isWindows()) {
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
                            // Split mode from the node page enters
                            // the config-intent hash, the device
                            // proof and the backend Grant request.
                            mode = settingsRef.value.split.mode.wireName,
                            splitSettings = settingsRef.value.split,
                        )
                    },
                    // Subscription-link mode: locally generated
                    // single-node projection via engine.startLocal
                    // (no Grant). Null in account mode.
                    localIntentProvider = {
                        accountController.localConnectIntent(
                            settingsRef.value.split,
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

    val skyArt = remember { loadArt("/art/sky.png") }
    // Official gradient-F window icon (site favicon.svg source,
    // Yi 2026-12-22) for taskbar / Alt-Tab on both windows.
    val windowIcon = remember {
        loadArt("/icon/flinkvpn-256.png")?.let { BitmapPainter(it) }
    }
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
    val mainWindowState = rememberWindowState(width = 1120.dp, height = 744.dp)
    var mainAwtWindow by remember { mutableStateOf<java.awt.Window?>(null) }
    // One "show the existing window" path for tray double-click,
    // tray menu, popup buttons and a second launch waking this
    // instance: un-hide, un-minimize and bring to front. Setting
    // visible=true alone left a minimized window minimized and a
    // background window behind other apps.
    fun openMain(screen: Screen? = null) {
        hideTrayPopup()
        if (screen != null) navRequest = screen
        windowVisible = true
        mainWindowState.isMinimized = false
        val awtWindow = mainAwtWindow
        if (awtWindow != null) {
            SwingUtilities.invokeLater {
                // Momentary always-on-top is the reliable way to
                // raise an existing window on Windows, where a
                // background process may otherwise only flash the
                // taskbar button.
                awtWindow.isAlwaysOnTop = true
                awtWindow.toFront()
                awtWindow.requestFocus()
                awtWindow.isAlwaysOnTop = false
            }
        }
    }
    val currentOpenMain by rememberUpdatedState { openMain() }
    LaunchedEffect(Unit) {
        singleInstance?.setWakeHandler {
            SwingUtilities.invokeLater { currentOpenMain() }
        }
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

    fun requestMainClose() {
        System.err.println(
            "FlyLink close requested: minimizeToTray=${settings.minimizeToTray} " +
                "trayAvailable=$trayAvailable",
        )
        when (closeAction(settings.minimizeToTray, trayAvailable = trayAvailable)) {
            CloseAction.HideToTray -> windowVisible = false
            CloseAction.Exit -> exitApplication()
        }
    }
    Window(
        onCloseRequest = { requestMainClose() },
        icon = windowIcon,
        title = if (backendConfig.isolated) tr("FlinkVPN（隔离模式）", "FlinkVPN (isolated)") else "FlinkVPN",
        state = mainWindowState,
        visible = windowVisible,
        // Yi 2026-12-21: sky.png is the whole-window background,
        // including the title strip — so the native title bar is
        // replaced by the in-app sky strip (logo left, drag area,
        // min/max/close right). Close still honours tray setting.
        undecorated = true,
        // NOT transparent (Yi 2026-12-22): with the old transparent
        // (layered) main window open, Win+Shift+S and PrintScreen
        // stopped working; with no FlyLink window they worked.
        // The window is opaque now and DWM supplies the native
        // rounded corners (see WindowsWindowChrome.kt); the glass
        // nav/cards/Atlas inside are unchanged.
    ) {
        // Smallest supported window (node-page concept 2026-12-22
        // verified at 960x640): below this the toolbar/drawer stop
        // being usable, so the window simply does not shrink past it.
        LaunchedEffect(Unit) { window.minimumSize = Dimension(960, 640) }
        // Native rounded corners while floating, square + flush
        // while maximized; re-applied on placement change and on
        // restore from tray. Win10/non-Windows: graceful no-op.
        val maximized =
            mainWindowState.placement == WindowPlacement.Maximized
        LaunchedEffect(window, maximized, windowVisible) {
            window.background = java.awt.Color(0xF4, 0xF7, 0xFC)
            applyWindowsWindowChrome(window, maximized)
        }
        // Returning from the web user center (or any browser trip)
        // refreshes the account summary so home + account update
        // together (concept 01/02 cross-page rule). Activations
        // within 10s merge into one sync; the controller also
        // drops repeats while a sync is in flight and discards
        // stale results after logout/account switch by generation.
        // Refresh never touches the live connection.
        val lastFocusSyncMs = remember { mutableStateOf(0L) }
        DisposableEffect(window) {
            mainAwtWindow = window
            val listener = object : WindowAdapter() {
                override fun windowActivated(e: WindowEvent) {
                    val now = System.currentTimeMillis()
                    if (now - lastFocusSyncMs.value < 10_000L) return
                    if (!accountRef.value.signedIn) return
                    lastFocusSyncMs.value = now
                    accountController.sync()
                }
            }
            window.addWindowListener(listener)
            onDispose {
                window.removeWindowListener(listener)
                if (mainAwtWindow == window) mainAwtWindow = null
            }
        }
        FlyLinkApp(
            state = snapshot.state,
            note = snapshot.note,
            buttonLabel = localizedButtonLabel(snapshot.buttonLabel),
            buttonEnabled = snapshot.buttonEnabled,
            onButtonClick = { controller.onButtonClick() },
            settings = settings,
            onSettingsChange = { applySettingsChange(it) },
            settingsSaveUi = settingsSaveUi,
            onRetrySettingsSave = {
                failedSettingsAttempt?.let { applySettingsChange(it) }
            },
            uiAccessibility = uiAccessibility,
            onOpenExternal = ::openExternal,
            skyArt = skyArt,
            shieldArt = shieldArt,
            mailArt = mailArt,
            account = accountState,
            onLogin = accountController::login,
            onImportSubLink = { url ->
                controller.disconnectIfConnected()
                accountController.importSubLink(url)
            },
            onRestoreSavedSubLink = {
                controller.disconnectIfConnected()
                accountController.restoreSavedSubLink()
            },
            onSubmitTotp = accountController::submitTotp,
            onCancelTotp = accountController::cancelTotp,
            onLogout = {
                // Identity switch/clear disconnects first so a live
                // tunnel never outlives its identity.
                controller.disconnectIfConnected()
                accountController.logout()
            },
            onRestore = accountController::restoreAccountSession,
            onSync = accountController::sync,
            onSelectNode = accountController::selectNode,
            onUseNode = { controller.useSelectedNode() },
            onToggleFavorite = accountController::toggleFavorite,
            onOpenPortal = accountController::openPortal,
            onWebLogin = accountController::loginWithWeb,
            onCancelWebLogin = accountController::cancelWebLogin,
            windowMaximized = mainWindowState.placement == WindowPlacement.Maximized,
            navRequest = navRequest,
            onNavRequestConsumed = { navRequest = null },
            titleBarDragContent = {
                WindowDraggableArea(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.fillMaxHeight())
                }
                // Official logo icons (Yi 2026-12-22): top of
                // the window, left of min/max/close, outside
                // the drag area so clicks land. Logo only,
                // every screen.
                TitleBarOfficialIcons(::openExternal)
                Spacer(Modifier.width(10.dp))
            },
            titleBarContent = {
                WindowControlButton(tr("最小化", "Minimize"), onClick = {
                    mainWindowState.isMinimized = true
                }) { color ->
                    FlinkIconGlyph(FlinkIcon.Minus, 15, color, strokeWidth = 1.6f)
                }
                WindowControlButton(
                    if (mainWindowState.placement == WindowPlacement.Maximized) {
                        tr("还原", "Restore")
                    } else {
                        tr("最大化", "Maximize")
                    },
                    onClick = {
                        mainWindowState.placement =
                            if (mainWindowState.placement == WindowPlacement.Maximized) {
                                WindowPlacement.Floating
                            } else {
                                WindowPlacement.Maximized
                            }
                    },
                ) { color ->
                    FlinkIconGlyph(
                        if (mainWindowState.placement == WindowPlacement.Maximized) FlinkIcon.Copy else FlinkIcon.Square,
                        if (mainWindowState.placement == WindowPlacement.Maximized) 11 else 12,
                        color,
                        strokeWidth = 2f,
                    )
                }
                WindowControlButton(tr("关闭", "Close"), close = true, onClick = { requestMainClose() }) { color ->
                    FlinkIconGlyph(FlinkIcon.X, 18, color, strokeWidth = 1.35f)
                }
            },
        )
    }

    // Tray popup card: undecorated OPAQUE white always-on-top
    // window anchored above the tray icon (DPI-corrected logical
    // click, same placement math as the right-click menu).
    // Clicking away closes it. It is only composed while open
    // (Yi 2026-12-22, screenshot-tool fix): closing removes it
    // from composition, which disposes the AWT window outright
    // instead of leaving a hidden always-on-top window resident.
    // NOT transparent (Yi 2026-12-22): the old transparent window
    // + translucent glass card let the previous window (account /
    // nodes page) show straight through the popup. Opaque white
    // surface, DWM native rounded corners like the main window.
    if (trayAvailable && trayPopupVisible) Window(
        onCloseRequest = { hideTrayPopup() },
        icon = windowIcon,
        title = "FlinkVPN",
        state = trayPopupState,
        undecorated = true,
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
        LaunchedEffect(window) {
            window.background = java.awt.Color.WHITE
            applyWindowsWindowChrome(window, maximized = false)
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
            skyArt = skyArt,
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

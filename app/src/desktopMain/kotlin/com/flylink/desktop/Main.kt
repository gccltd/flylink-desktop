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
import androidx.compose.ui.window.WindowScope
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.flylink.desktop.account.AccountController
import com.flylink.desktop.grant.CngDeviceKeyStore
import com.flylink.desktop.grant.ConnectIntent
import com.flylink.desktop.grant.FileDeviceIdStore
import com.flylink.desktop.grant.HttpGrantBackend
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.account.BackendConfigResult
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.parseBackendConfig
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Point
import java.awt.event.WindowFocusListener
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
 * Window lifecycle: engine controller, account controller, UI
 * snapshots and settings live at application scope, so hiding
 * to the tray can never lose the connection state or the
 * signed-in session. The main Window itself is only composed
 * while visible (v0.1.17 memory): hiding disposes the whole
 * window scene (Skia surface, layer tree, page bitmaps) instead
 * of keeping it resident in the tray, and restoring rebuilds
 * it. Closing follows the persisted minimize-to-tray setting;
 * with it off (or no tray icon), closing exits.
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
    // Theme: OS appearance for UiTheme.System, re-detected while
    // following the system so an OS switch repaints the app.
    var systemDark by remember { mutableStateOf(detectSystemDark()) }
    // Poll only while visible (v0.1.13): a tray-hidden window
    // does not repaint, and restoring re-detects immediately.
    LaunchedEffect(settings.theme, windowVisible) {
        if (settings.theme == UiTheme.System && windowVisible) {
            while (true) {
                systemDark = detectSystemDark()
                delay(30_000L)
            }
        }
    }
    // Hiding to the tray: hint a GC so the capped heap shrinks
    // back toward the OS while the app sits idle in the tray
    // (G1 returns free regions on a full GC). Restore is
    // unaffected; composition/state are never disposed.
    LaunchedEffect(windowVisible) {
        if (!windowVisible) {
            settingsSaveScope.launch { System.gc() }
        }
    }
    // Automatic update check once at launch (real GitHub
    // releases request); Settings shows the result and can
    // re-check. Download/upgrade happens only on the user's
    // tap, after digest + signature verification.
    val updateChecker = remember { UpdateChecker() }
    val updateInstaller = remember { UpdateInstaller() }
    var initialUpdateResult by remember {
        mutableStateOf<UpdateCheckResult?>(null)
    }
    // Daily automatic check, governed by the secondary small
    // switch in Settings; the capsule download button is the
    // main action either way (Yi 2026-12-23).
    LaunchedEffect(settings.autoUpdateCheck) {
        if (settings.autoUpdateCheck) {
            while (true) {
                initialUpdateResult = updateChecker.check()
                delay(24L * 60 * 60 * 1000)
            }
        }
    }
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
                // Launch-at-startup is real OS state (HKCU Run key):
                // apply it first; a registry failure rolls the
                // switch back instead of persisting a lie.
                val autostartOk = if (
                    newSettings.launchAtStartup != lastSavedSettings.launchAtStartup
                ) {
                    applyLaunchAtStartup(newSettings.launchAtStartup)
                } else {
                    true
                }
                autostartOk && settingsStore.save(newSettings)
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
                            settingsRef.value.killSwitch,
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

    val skyArt = remember { loadArt("/art/sky.jpg") }
    // Official gradient-F window icon (site favicon.svg source,
    // Yi 2026-12-22) for taskbar / Alt-Tab on both windows.
    val windowIcon = remember {
        loadArt("/icon/flinkvpn-256.png")?.let { BitmapPainter(it) }
    }
    // Page-scoped art (v0.1.13 memory): shield/mail decoded
    // bitmaps (~2 MiB each) exist only while an auth/NoPlan
    // screen is current; on the main screens they are dropped
    // instead of being held for the life of the process. The
    // app reports screen changes via onScreenChanged below;
    // first composition loads them if it starts on auth.
    var shieldArt by remember { mutableStateOf<ImageBitmap?>(null) }
    var mailArt by remember { mutableStateOf<ImageBitmap?>(null) }
    // Tray hide drops page art too (v0.1.17 memory): decoded
    // bitmaps are reloaded on restore via onScreenChanged.
    LaunchedEffect(windowVisible) {
        if (!windowVisible) {
            shieldArt = null
            mailArt = null
        }
    }
    fun onScreenChanged(screen: Screen) {
        if (screen.isAuth || screen == Screen.NoPlan) {
            if (shieldArt == null) shieldArt = loadArt("/art/shield.jpg")
            if (mailArt == null) mailArt = loadArt("/art/mail.jpg")
        } else {
            shieldArt = null
            mailArt = null
        }
    }

    // Swing tray menu with an explicit CJK font (see TrayMenu.kt):
    // the Windows native AWT tray menu ignores setFont, so on a
    // non-Chinese Windows locale its Chinese labels were tofu.
    var navRequest by remember { mutableStateOf<Screen?>(null) }
    val mainWindowState = rememberWindowState(width = 1120.dp, height = 744.dp)
    var mainAwtWindow by remember { mutableStateOf<java.awt.Window?>(null) }
    // One "show the existing window" path for tray double-click,
    // tray menu, popup buttons and a second launch waking this
    // instance: un-hide, un-minimize and bring to front. Setting
    // visible=true alone left a minimized window minimized and a
    // background window behind other apps.
    fun openMain(screen: Screen? = null) {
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
    // Tray right-click quick popup (Yi 2026-12-22): Compose card
    // window anchored above the tray icon; left click opens main.
    var trayPopupVisible by remember { mutableStateOf(false) }
    val trayPopupState = rememberWindowState(width = 380.dp, height = 580.dp)
    // Tray session timer, timestamp-based like the home one:
    // ticks only while the popup is actually visible, so a
    // tray-hidden app does no per-second recomposition, and
    // opening the popup shows true elapsed time (v0.1.13).
    var trayConnectedSeconds by remember { mutableStateOf(0L) }
    var trayConnectedMark by remember {
        mutableStateOf<kotlin.time.TimeMark?>(null)
    }
    LaunchedEffect(snapshot.state) {
        trayConnectedMark = if (snapshot.state == ConnectionState.Connected) {
            kotlin.time.TimeSource.Monotonic.markNow()
        } else {
            null
        }
        trayConnectedSeconds = 0L
    }
    LaunchedEffect(trayConnectedMark, trayPopupVisible) {
        val mark = trayConnectedMark ?: return@LaunchedEffect
        if (!trayPopupVisible) return@LaunchedEffect
        while (true) {
            trayConnectedSeconds = mark.elapsedNow().inWholeSeconds
            delay(1000L)
        }
    }
    if (trayAvailable) FlyLinkTray(
        tooltip = "FlinkVPN${if (backendConfig.isolated) tr("（隔离模式）", " (isolated)") else ""} · ${snapshot.state.localizedLabel()}",
        onLeftClick = {
            trayPopupVisible = false
            openMain()
        },
        onDoubleClick = {
            trayPopupVisible = false
            openMain()
        },
        onRightClickPopup = { logicalClick: Point ->
            if (trayPopupVisible) {
                trayPopupVisible = false
            } else {
                val location = trayPopupWindowLocation(
                    logicalClick, Dimension(380, 580),
                )
                trayPopupState.position = WindowPosition(
                    location.x.dp, location.y.dp,
                )
                trayPopupVisible = true
            }
        },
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
    // Only composed while visible (v0.1.17 memory): tray hide
    // disposes the window scene; app-scope state survives.
    if (windowVisible) Window(
        onCloseRequest = { requestMainClose() },
        icon = windowIcon,
        title = if (backendConfig.isolated) tr("FlinkVPN（隔离模式）", "FlinkVPN (isolated)") else "FlinkVPN",
        state = mainWindowState,
        visible = windowVisible,
        // Yi 2026-12-21: sky.jpg is the whole-window background,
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
            // Come to the foreground on first show (v0.1.13):
            // after a manual install or capsule update the MSI
            // launches us from the installer, and Windows may
            // otherwise only flash the taskbar button. Momentary
            // always-on-top is the reliable raise, same as
            // openMain() for tray/second-launch wakes.
            SwingUtilities.invokeLater {
                window.isAlwaysOnTop = true
                window.toFront()
                window.requestFocus()
                window.isAlwaysOnTop = false
            }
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
            systemDark = systemDark,
            onCheckForUpdates = { updateChecker.check() },
            initialUpdateResult = initialUpdateResult,
            onDownloadAndInstall = { available, onProgress ->
                val result = updateInstaller.downloadVerifyAndLaunch(
                    available, onProgress,
                )
                if (result == UpdateInstallResult.Launched) {
                    // Upgrade replaces our files: exit the GUI
                    // (tray included) so nothing holds them and
                    // the old version cannot wake against new
                    // files. Installer already runs elevated.
                    settingsSaveScope.launch {
                        kotlinx.coroutines.delay(800)
                        exitApplication()
                    }
                }
                result
            },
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
            onTestLatency = accountController::testNodeLatency,
            onOpenPortal = accountController::openPortal,
            onWebLogin = accountController::loginWithWeb,
            onCancelWebLogin = accountController::cancelWebLogin,
            windowMaximized = mainWindowState.placement == WindowPlacement.Maximized,
            windowVisible = windowVisible,
            onScreenChanged = ::onScreenChanged,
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
    if (trayPopupVisible) {
        Window(
            onCloseRequest = { trayPopupVisible = false },
            icon = windowIcon,
            title = "FlinkVPN",
            state = trayPopupState,
            visible = true,
            undecorated = true,
            resizable = false,
            alwaysOnTop = true,
        ) {
            // Opaque white card; DWM supplies rounded corners +
            // the single soft shadow on Windows. Clicking
            // outside (focus loss) closes the popup.
            LaunchedEffect(window) {
                window.background = java.awt.Color.WHITE
                applyWindowsWindowChrome(window, maximized = false)
                window.toFront()
                window.requestFocus()
            }
            DisposableEffect(window) {
                val listener = object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent) {}
                    override fun windowLostFocus(e: WindowEvent) {
                        trayPopupVisible = false
                    }
                }
                window.addWindowFocusListener(listener)
                onDispose { window.removeWindowFocusListener(listener) }
            }
            TrayPopupContent(
                state = snapshot.state,
                buttonLabel = localizedButtonLabel(snapshot.buttonLabel),
                buttonEnabled = snapshot.buttonEnabled,
                onPowerClick = { controller.onButtonClick() },
                connectedSeconds = trayConnectedSeconds,
                connectedNodeId = if (
                    snapshot.state == ConnectionState.Connected
                ) {
                    accountState.nodePrefs?.selectedNodeId
                } else {
                    null
                },
                account = accountState,
                onOpenMain = {
                    trayPopupVisible = false
                    openMain()
                },
                onOpenNodes = {
                    trayPopupVisible = false
                    openMain(Screen.Nodes)
                },
                onOpenSettings = {
                    trayPopupVisible = false
                    openMain(Screen.Settings)
                },
                onExit = ::exitApplication,
                skyArt = skyArt,
                fontScale = settings.fontChoice.scale,
            )
        }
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

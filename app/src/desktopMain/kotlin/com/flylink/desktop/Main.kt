package com.flylink.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.flylink.desktop.account.AccountController
import java.awt.Desktop
import java.net.URI

/**
 * Desktop entry point (Windows/macOS/Linux JVM host).
 *
 * Phase 6: the account controller restores a remembered Cognito
 * session (DPAPI-backed on Windows, memory-only elsewhere), and the
 * subscription/node surface shows real server data. On Windows the
 * connect button still drives the real Named Pipe IPC client (hello +
 * status receipts decide the displayed state); selecting a node does
 * not start the engine — grant/config staging is a later phase, so
 * the UI never simulates a connection.
 */
fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "FlyLink") {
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
        val engineController = remember {
            EngineController(onSnapshot = { snapshot = it })
        }
        var accountState by remember { mutableStateOf(AccountUiState()) }
        val accountController = remember {
            AccountController.create(
                openUrl = { url ->
                    if (Desktop.isDesktopSupported() &&
                        Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
                    ) {
                        Desktop.getDesktop().browse(URI.create(url))
                    } else {
                        throw IllegalStateException("browse unsupported")
                    }
                },
                onState = { accountState = it },
            )
        }
        LaunchedEffect(Unit) { accountController.restore() }
        FlyLinkApp(
            state = snapshot.state,
            note = snapshot.note,
            buttonLabel = snapshot.buttonLabel,
            buttonEnabled = snapshot.buttonEnabled,
            onButtonClick = { engineController.onButtonClick() },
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

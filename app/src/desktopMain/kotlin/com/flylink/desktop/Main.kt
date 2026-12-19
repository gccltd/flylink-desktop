package com.flylink.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.skia.Image

/**
 * Desktop entry point (Windows/macOS/Linux JVM host).
 *
 * Window follows concept V1.0: 1120x744, left nav, tray shortcut.
 * On Windows the connect button drives the real Named Pipe IPC client
 * (hello + status receipts decide the displayed state). On other hosts
 * the engine bridge is not wired yet, so the button stays disabled
 * with an honest note instead of pretending to connect.
 */
private fun loadArt(path: String): ImageBitmap? = try {
    object {}.javaClass.getResourceAsStream(path)?.use { stream ->
        Image.makeFromEncoded(stream.readBytes()).toComposeImageBitmap()
    }
} catch (e: Exception) {
    null
}

fun main() = application {
    val trayState = rememberTrayState()
    var windowVisible by remember { mutableStateOf(true) }
    // Tray shortcut panel (concept screen 15): status lives in the main
    // window; tray offers show/hide and quit. Exit while connected will
    // prompt once engine start is wired; today nothing can be connected
    // without a grant, so quit is direct and honest.
    val trayIcon = remember { loadArt("/art/shield.jpg") }
    if (trayIcon != null) Tray(
        state = trayState,
        icon = BitmapPainter(trayIcon),
        tooltip = "FlinkVPN",
        onAction = { windowVisible = true },
        menu = {
            Item("打开 FlinkVPN", onClick = { windowVisible = true })
            Item("隐藏到托盘", onClick = { windowVisible = false })
            Separator()
            Item("退出", onClick = ::exitApplication)
        },
    )
    if (windowVisible) {
        Window(
            onCloseRequest = { windowVisible = false },
            title = "FlinkVPN",
            state = rememberWindowState(width = 1120.dp, height = 744.dp),
        ) {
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
            val controller = remember {
                EngineController(onSnapshot = { snapshot = it })
            }
            val atlasArt = remember { loadArt("/art/atlas.jpg") }
            val shieldArt = remember { loadArt("/art/shield.jpg") }
            val mailArt = remember { loadArt("/art/mail.jpg") }
            FlyLinkApp(
                state = snapshot.state,
                note = snapshot.note,
                buttonLabel = snapshot.buttonLabel,
                buttonEnabled = snapshot.buttonEnabled,
                onButtonClick = { controller.onButtonClick() },
                atlasArt = atlasArt,
                shieldArt = shieldArt,
                mailArt = mailArt,
            )
        }
    }
}

package com.flylink.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

/**
 * Desktop entry point (Windows/macOS/Linux JVM host).
 *
 * On Windows the connect button drives the real Named Pipe IPC client
 * (hello + status receipts decide the displayed state). On other hosts
 * the engine bridge is not wired yet (macOS Native Host is a later
 * stage), so the button stays disabled with an honest note instead of
 * pretending to connect.
 */
fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "FlyLink") {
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
        FlyLinkApp(
            state = snapshot.state,
            note = snapshot.note,
            buttonLabel = snapshot.buttonLabel,
            buttonEnabled = snapshot.buttonEnabled,
            onButtonClick = { controller.onButtonClick() },
        )
    }
}

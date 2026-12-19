package com.flylink.desktop

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

/** Desktop entry point (Windows/macOS/Linux JVM host). */
fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "FlyLink") {
        FlyLinkApp()
    }
}

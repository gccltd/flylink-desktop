package poc.cmp

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

/**
 * Desktop entry point. Compile-verified in this POC; not launched here
 * because the VM has no display (headless render test covers drawing).
 */
fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "FlyLink CMP POC") {
        FlyLinkPocApp()
    }
}

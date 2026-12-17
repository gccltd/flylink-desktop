package poc.cmp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Platform label supplied by each leaf target (androidMain / desktopMain). */
expect fun platformLabel(): String

/** Pure state logic shared by both targets; unit-tested in commonTest. */
data class PocState(val connected: Boolean = false, val taps: Int = 0) {
    fun toggle(): PocState = copy(connected = !connected, taps = taps + 1)
    val statusText: String get() = if (connected) "Connected" else "Disconnected"
}

val pocNodes = listOf("JP-Tokyo", "SG-Singapore", "US-LosAngeles")

/**
 * The shared Composable under test: one implementation in commonMain,
 * compiled for Android and desktop JVM. Uses Material3, state,
 * LazyColumn and semantics - representative of a real shared screen.
 */
@Composable
fun FlyLinkPocApp() {
    var state by remember { mutableStateOf(PocState()) }
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF101418)) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "FlyLink CMP POC",
                    color = Color.White,
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.semantics { contentDescription = "poc-title" },
                )
                Text(
                    text = "Platform: ${platformLabel()}",
                    color = Color(0xFF9FD8FF),
                    modifier = Modifier.semantics { contentDescription = "poc-platform" },
                )
                Text(
                    text = "Status: ${state.statusText} (taps=${state.taps})",
                    color = if (state.connected) Color(0xFF7CFC9A) else Color(0xFFFFC46B),
                    modifier = Modifier.semantics { contentDescription = "poc-status" },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { state = state.toggle() }) {
                        Text(if (state.connected) "Disconnect" else "Connect")
                    }
                    Switch(checked = state.connected, onCheckedChange = { state = state.toggle() })
                }
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(pocNodes) { node ->
                        Text(text = node, color = Color.White, modifier = Modifier.padding(vertical = 6.dp))
                    }
                }
            }
        }
    }
}

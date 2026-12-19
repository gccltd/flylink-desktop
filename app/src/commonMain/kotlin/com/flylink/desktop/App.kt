package com.flylink.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.label

/**
 * Formal desktop UI (Windows MVP first), state-hoisted: the desktop host
 * owns the engine IPC client and feeds this screen the connection state
 * exactly as reported by the helper receipt.
 *
 * Honest-state rule: [ConnectionState.Connected] is only ever shown when
 * the helper itself reported CONNECTED. Until account/subscription/grant
 * are wired, a successful hello+status probe leaves the state
 * [ConnectionState.Disconnected] with an explanatory [note]; an
 * unreachable helper is [ConnectionState.Failed]. No simulated connection.
 */
@Composable
fun FlyLinkApp(
    state: ConnectionState = ConnectionState.Disconnected,
    note: String = "开发版：账号、订阅与节点接入完成后开放连接。",
    buttonLabel: String = "连接",
    buttonEnabled: Boolean = false,
    onButtonClick: () -> Unit = {},
) {
    MaterialTheme {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("FlyLink", style = MaterialTheme.typography.headlineMedium)
            Text(state.label(), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onButtonClick, enabled = buttonEnabled) {
                Text(buttonLabel)
            }
            Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
}

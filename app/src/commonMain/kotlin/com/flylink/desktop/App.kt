package com.flylink.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Formal desktop UI shell (Windows MVP first).
 *
 * Honest-state rule: the engine helper IPC is not wired into this build yet,
 * so the connect action is disabled and labelled as such. This screen must
 * never present a simulated "connected" state.
 */
@Composable
fun FlyLinkApp() {
    var state by remember { mutableStateOf<ConnectionState>(ConnectionState.Disconnected) }
    MaterialTheme {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("FlyLink", style = MaterialTheme.typography.headlineMedium)
            Text(state.label(), style = MaterialTheme.typography.bodyLarge)
            Button(
                onClick = { state = state.transition(ConnectionEvent.CONNECT_REQUESTED) },
                enabled = false,
            ) {
                Text("连接（引擎接入中）")
            }
            Text(
                "开发版：账号、订阅与节点接入完成后开放连接。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

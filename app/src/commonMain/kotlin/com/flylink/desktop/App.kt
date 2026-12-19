package com.flylink.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.label

/**
 * Formal desktop UI, state-hoisted. Phase 6 adds the real account /
 * subscription / node surface on top of the engine shell:
 * production Cognito login (SRP + optional TOTP, password never
 * stored), real subscription/nodes or honest empty states (no example
 * data), Portal deep links for commercial flows. Connected still only
 * comes from the helper receipt; selecting a node fakes nothing.
 */
@Composable
fun FlyLinkApp(
    state: ConnectionState = ConnectionState.Disconnected,
    note: String = "开发版：账号、订阅与节点接入完成后开放连接。",
    buttonLabel: String = "连接",
    buttonEnabled: Boolean = false,
    onButtonClick: () -> Unit = {},
    account: AccountUiState = AccountUiState(),
    onLogin: (email: String, password: String, remember: Boolean) -> Unit =
        { _, _, _ -> },
    onSubmitTotp: (String) -> Unit = {},
    onCancelTotp: () -> Unit = {},
    onLogout: () -> Unit = {},
    onRestore: () -> Unit = {},
    onSync: () -> Unit = {},
    onSelectNode: (String) -> Unit = {},
    onToggleFavorite: (String) -> Unit = {},
    onOpenPortal: (PortalDestination) -> Unit = {},
) {
    MaterialTheme {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("FlyLink", style = MaterialTheme.typography.headlineMedium)
            }
            item {
                AccountSection(
                    account = account,
                    onLogin = onLogin,
                    onSubmitTotp = onSubmitTotp,
                    onCancelTotp = onCancelTotp,
                    onLogout = onLogout,
                    onRestore = onRestore,
                    onSync = onSync,
                    onOpenPortal = onOpenPortal,
                )
            }
            if (account.signedIn) {
                item { SubscriptionSection(account.subscription) }
                item {
                    NodeSection(
                        account = account,
                        onSelectNode = onSelectNode,
                        onToggleFavorite = onToggleFavorite,
                        onSync = onSync,
                    )
                }
                item { PortalSection(onOpenPortal) }
            }
            item {
                Column {
                    Spacer(Modifier.height(8.dp))
                    Text(state.label(), style = MaterialTheme.typography.bodyLarge)
                    Button(onClick = onButtonClick, enabled = buttonEnabled) {
                        Text(buttonLabel)
                    }
                    Text(note, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

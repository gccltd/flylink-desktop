package com.flylink.desktop

import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.SubscriptionSnapshot

enum class AccountPhase {
    /** Trying to restore a remembered session at launch. */
    RESTORING,
    SIGNED_OUT,
    SIGNING_IN,
    TOTP_REQUIRED,
    SIGNED_IN,
}

/**
 * Immutable account snapshot fed to the UI. Subscription/nodes are
 * always real server data or honest empty states — never examples.
 */
data class AccountUiState(
    val phase: AccountPhase = AccountPhase.RESTORING,
    val email: String? = null,
    /** Prefill for the login form (remembered account), if any. */
    val rememberedEmail: String? = null,
    val subscription: SubscriptionSnapshot? = null,
    val nodes: List<NodeItem> = emptyList(),
    val nodePrefs: NodePrefs? = null,
    val syncing: Boolean = false,
    val lastSyncEpochMs: Long? = null,
    /** Plain-language error (login / sync), shown verbatim. */
    val error: String? = null,
    /** Plain-language notice (logout, vanished node, expiry…). */
    val notice: String? = null,
    /** e.g. "Windows DPAPI（当前用户）" or the honest memory-only label. */
    val secureStoreLabel: String = "",
    val persistentSessionAvailable: Boolean = false,
    /**
     * Explicit logout could not delete the local session. The UI must
     * keep a retry-logout entry; restore stays blocked by tombstone.
     */
    val logoutCleanupPending: Boolean = false,
    /**
     * Non-null only in isolated-backend mode (or when isolation is
     * misconfigured and login/connect are blocked): shown as a
     * persistent banner so isolation is never silent.
     */
    val backendBanner: String? = null,
    /**
     * True only in isolated-backend mode: login is the isolated
     * test username + password (iso-login, ~1h, nothing remembered,
     * no register/reset/Portal entries), never a production email
     * account. False in production and when isolation is
     * misconfigured (login blocked, banner explains).
     */
    val isolatedMode: Boolean = false,
) {
    val signedIn: Boolean get() = phase == AccountPhase.SIGNED_IN
    val busy: Boolean
        get() = syncing || phase == AccountPhase.SIGNING_IN ||
            phase == AccountPhase.RESTORING
}

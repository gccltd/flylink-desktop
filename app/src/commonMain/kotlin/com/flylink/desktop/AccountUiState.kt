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

/** Where the current nodes come from. */
enum class NodeSource {
    /** FlinkVPN account (Cognito + Grant connect channel). */
    ACCOUNT,

    /** User-pasted subscription link (local connect channel). */
    SUBSCRIPTION_LINK,
}

/**
 * One node's measured latency (Yi 2026-12-22: 收藏列改为延迟列).
 * Every value is a real probe result or an honest non-result —
 * never an estimate. Absent from the map = not tested yet (—).
 */
/** Why a latency probe produced no number (Yi 2026-12-23:
 *  third-party nodes all showed a bare 超时 with no way to tell
 *  DNS poisoning from a blackholed direct path). */
enum class LatencyFailReason {
    /** Hostname could not be resolved to a public address. */
    DNS,
    /** TCP/UDP to the node got no answer (blackholed path). */
    NO_ANSWER,
    /** Node port actively refused the connection. */
    REFUSED,
    /** System-proxy CONNECT/SOCKS path failed or was rejected. */
    PROXY,
    /** Local TUN/proxy stack answered instantly (<3ms): the
     *  handshake never reached the node, so no honest ms. */
    LOCAL_ANSWER,
    /** Anything else (unreachable, …). */
    UNREACHABLE,
    /** No physical-interface direct path could be bound/forced
     *  (Yi 2026-12-23 v0.1.13): latency is only ever measured
     *  direct, bypassing TUN/proxy, so this shows
     *  失败·无法直连测速 instead of a tunnel-measured ms. */
    NO_DIRECT_PATH,
}

sealed interface NodeLatency {
    /** Probe in flight. */
    data object Testing : NodeLatency

    /** Real round trip in milliseconds. */
    data class Ok(val ms: Long) : NodeLatency

    /** No answer within the probe timeout, with the reason. */
    data class Timeout(
        val reason: LatencyFailReason = LatencyFailReason.NO_ANSWER,
    ) : NodeLatency

    /** Probe failed, with the reason. */
    data class Failed(
        val reason: LatencyFailReason = LatencyFailReason.UNREACHABLE,
    ) : NodeLatency
}

/**
 * Immutable account snapshot fed to the UI. Subscription/nodes are
 * always real server data or honest empty states — never examples.
 * In subscription-link mode [phase] is SIGNED_IN with [email] and
 * [subscription] null: the identity is the imported link, which is
 * never shown back.
 */
data class AccountUiState(
    val phase: AccountPhase = AccountPhase.RESTORING,
    val email: String? = null,
    /** Prefill for the login form (remembered account), if any. */
    val rememberedEmail: String? = null,
    val subscription: SubscriptionSnapshot? = null,
    val nodes: List<NodeItem> = emptyList(),
    val nodePrefs: NodePrefs? = null,
    /** Measured latency per node id; absent = not tested (—). */
    val nodeLatency: Map<String, NodeLatency> = emptyMap(),
    /** A latency test run is in flight. */
    val latencyTesting: Boolean = false,
    val syncing: Boolean = false,
    val lastSyncEpochMs: Long? = null,
    /** Plain-language error (login / sync), shown verbatim. */
    val error: String? = null,
    /** Plain-language notice (logout, vanished node, expiry…). */
    val notice: String? = null,
    /** Plain-language secure-store label shown to the user. */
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
    /** Node source of the current identity. */
    val source: NodeSource = NodeSource.ACCOUNT,
    /** A subscription link is stored on this device (DPAPI). */
    val hasSubLink: Boolean = false,
    /** Importing a pasted link right now. */
    val subLinkImporting: Boolean = false,
    /** Local HH:mm of the last sync, for the source bar. */
    val lastSyncLabel: String? = null,
    /**
     * A web-login hand-off is waiting for the browser confirm +
     * loopback callback (phase SIGNING_IN). The login form shows
     * the waiting state and a cancel entry; never true in
     * isolated mode, where web login is not offered.
     */
    val webLoginWaiting: Boolean = false,
) {
    val signedIn: Boolean get() = phase == AccountPhase.SIGNED_IN
    val subLinkMode: Boolean
        get() = source == NodeSource.SUBSCRIPTION_LINK && signedIn
    val busy: Boolean
        get() = syncing || subLinkImporting || webLoginWaiting ||
            phase == AccountPhase.SIGNING_IN ||
            phase == AccountPhase.RESTORING
}

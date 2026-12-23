package com.flylink.desktop.account

import com.flylink.desktop.AccountPhase
import com.flylink.desktop.AccountUiState
import com.flylink.desktop.NodeLatency
import com.flylink.desktop.NodeSource
import com.flylink.shared.core.account.AuthKind
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.NodeEndpoint
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.PortalConfig
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.RawSubProxy
import com.flylink.shared.core.account.SecureSessionStore
import com.flylink.shared.core.account.StoredSession
import com.flylink.shared.core.account.StoredSubLink
import com.flylink.shared.core.account.buildSubLinkProjection
import com.flylink.shared.core.account.parseSubscriptionLinkArtifact
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.reconcileNodePrefs
import java.net.InetAddress
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Subscription-mode connect payload (projection wiped by caller). */
class LocalConnectIntent(
    val nodeName: String?,
    val projection: ByteArray,
) {
    override fun toString(): String =
        "LocalConnectIntent(nodeName=$nodeName, projection=[REDACTED])"
}

/**
 * Owns the account session on a background thread.
 *
 * Security rules enforced here:
 * - The password exists only for the login call; it is never stored,
 *   logged, or put in UI state.
 * - Only the refresh token is persisted, only via [SecureSessionStore]
 *   (DPAPI on Windows), and only when "记住登录" is on.
 * - Logout / account switch clears the stored session, node prefs and
 *   every in-memory account cache (subscription, nodes, tokens) and
 *   bumps a generation counter so in-flight syncs cannot resurrect
 *   the previous account's data. Server-side revocation has no
 *   verified native endpoint, so sign-out is local and says so.
 * - A 401 triggers one refresh-and-retry; a failed refresh clears the
 *   stored session and lands on an honest "登录已过期" state.
 * - Web login ("通过 FlinkVPN 登录"): loopback + PKCE hand-off to the
 *   Portal, redeemed for the backend's own revocable desktop
 *   session (authKind=web, remembered by default like the web
 *   sign-in). Refresh/revoke for that kind go to the desktop-login
 *   endpoints, never to Cognito; a Cognito refresh token is never
 *   presented there either. Logout revokes a web session
 *   best-effort after the local clear. Password changes / web
 *   sign-out do not revoke it (30d cap + reuse detection + logout
 *   revoke are the controls). Isolated mode never offers it.
 * - Isolated mode (config.isolated): login is the backend's
 *   iso-login test account via [IsoLoginAuthGateway] — a ~1h token
 *   with no refresh token. Nothing is remembered (restore never
 *   resurrects an iso session), expiry means signing in again, and
 *   the same token authorizes entitlements/nodes/Grant calls,
 *   which already point at the isolated origin. Production login
 *   (Cognito) is unchanged.
 */
class AccountController(
    private val auth: AuthGateway,
    private val api: PortalApi,
    private val store: SecureSessionStore,
    private val openUrl: (String) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onState: (AccountUiState) -> Unit,
    private val config: DesktopBackendConfig =
        DesktopBackendConfig.production(),
    /** Non-null: isolation misconfigured; login/restore are blocked. */
    private val configError: String? = null,
    private val subLinkFetcher: SubLinkFetcher = HttpSubLinkFetcher(),
    /** Real latency probe; injectable for tests. */
    private val latencyProbe: (NodeEndpoint) -> NodeLatency =
        NodeLatencyProbe()::probe,
    private val webLogin: DesktopWebLoginGateway =
        HttpDesktopWebLoginGateway(config),
    webLoginRunner: WebLoginRunner? = null,
) {
    private val webLoginRunner: WebLoginRunner =
        webLoginRunner ?: DesktopWebLoginFlow(webLogin)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "flylink-account-controller").apply { isDaemon = true }
    }
    private val generation = AtomicLong(0)

    @Volatile
    private var state = AccountUiState(
        phase = if (configError != null) {
            AccountPhase.SIGNED_OUT
        } else {
            AccountPhase.RESTORING
        },
        error = configError,
        secureStoreLabel = store.protectionLabel,
        persistentSessionAvailable = store.persistentAvailable,
        backendBanner = configError ?: config.bannerLabel,
        isolatedMode = config.isolated && configError == null,
        hasSubLink = runCatching { store.hasStoredSubLink() }
            .getOrDefault(false),
    )

    // Memory-only session material. Never logged, never in UI state.
    // Retained raw subscription proxies (credentials), keyed by node
    // id. Memory only; cleared on identity switch / clear / logout.
    @Volatile
    private var rawSubProxies: Map<String, RawSubProxy> = emptyMap()

    // Memory-only probe endpoints for account nodes, keyed by node
    // id. Never persisted/logged/shown; cleared with the identity.
    @Volatile
    private var nodeEndpoints: Map<String, NodeEndpoint> = emptyMap()

    /** Monotonic latency-run id; stale probe results are dropped. */
    private val latencyRun = AtomicLong(0)
    private var accessToken: String? = null
    private var accessExpiresAtMs: Long = 0
    private var refreshToken: String? = null
    private var accountId: String? = null
    private var email: String? = null
    private var rememberMe: Boolean = true
    private var authKind: AuthKind = AuthKind.COGNITO
    /** A web-login thread is alive (waiting or tearing down). */
    @Volatile
    private var webLoginActive: Boolean = false
    private var pendingTotp: AuthOutcome.TotpRequired? = null
    private var pendingRememberMe: Boolean = true

    private fun emit(transform: (AccountUiState) -> AccountUiState) {
        state = transform(state)
        onState(state)
    }

    fun currentState(): AccountUiState = state

    /**
     * Fresh access token for the BE-GRANT-01 connect chain, or null
     * when signed out / refresh fails. Called on the engine
     * controller thread at click time; the token is used once for the
     * Grant application and never stored by the caller.
     * CONFLICT-NOTE: first line is editing this file (11 anomalies);
     * this accessor is additive only.
     */
    fun accessTokenForDesktopGrant(): String? = try {
        ensureAccessToken()
        accessToken
    } catch (e: Exception) {
        null
    }

    /**
     * Launch restore: whichever identity was last active wins. An
     * active subscription link re-syncs itself; otherwise the
     * remembered account session restores as before. The two never
     * delete each other.
     */
    fun restore() = restoreInternal(forceAccount = false)

    /** Login-page "恢复登录": account session specifically. */
    fun restoreAccountSession() = restoreInternal(forceAccount = true)

    private fun restoreInternal(forceAccount: Boolean) {
        if (configError != null && forceAccount) {
            emit { it.copy(phase = AccountPhase.SIGNED_OUT, error = configError) }
            return
        }
        if (!forceAccount) {
            val storedLink = runCatching { store.loadSubLink() }.getOrNull()
            if (storedLink != null && storedLink.active) {
                val gen = generation.incrementAndGet()
                emit {
                    it.copy(
                        phase = AccountPhase.RESTORING,
                        source = NodeSource.SUBSCRIPTION_LINK,
                        hasSubLink = true,
                        error = null,
                    )
                }
                executor.execute {
                    syncSubLinkLocked(gen, storedLink.url, saveAsActive = true)
                }
                return
            }
        }
        if (configError != null) {
            // No active subscription link and the account backend is
            // misconfigured: signed out with the config error.
            emit { it.copy(phase = AccountPhase.SIGNED_OUT, error = configError) }
            return
        }
        if (config.isolated) {
            // Iso sessions are never remembered (no refresh token):
            // clear any session an older build may have stored in
            // this namespace so it cannot be resurrected, keep node
            // prefs, and land signed out for a fresh iso-login.
            runCatching { store.markLoggedOut() }
            runCatching { store.clearSession() }
            emit {
                it.copy(
                    phase = AccountPhase.SIGNED_OUT,
                    rememberedEmail = null,
                    error = null,
                )
            }
            return
        }
        val gen = generation.get()
        executor.execute {
            if (runCatching { store.isLoggedOut() }.getOrDefault(false)) {
                // Explicit logout tombstone: never restore the old
                // account, even if its session file survived deletion.
                val cleared = clearStoreVerified()
                emit {
                    it.copy(
                        phase = AccountPhase.SIGNED_OUT,
                        rememberedEmail = null,
                        logoutCleanupPending = !cleared,
                        error = if (cleared) null else
                            "本机保存的登录状态未能清除，" +
                                "请重试退出或手动删除本机数据。",
                        notice = if (cleared) null else it.notice,
                    )
                }
                return@execute
            }
            val stored = runCatching { store.loadSession() }.getOrNull()
            if (stored == null) {
                emit {
                    it.copy(
                        phase = AccountPhase.SIGNED_OUT,
                        rememberedEmail = null,
                    )
                }
                return@execute
            }
            if (stored.savedAtEpochMs > 0 &&
                nowMs() - stored.savedAtEpochMs > PortalConfig.REFRESH_TOKEN_VALIDITY_MS
            ) {
                val cleared = clearStoreVerified()
                emit {
                    it.copy(
                        phase = AccountPhase.SIGNED_OUT,
                        rememberedEmail = stored.email,
                        notice = "登录已过期，请重新登录。",
                        logoutCleanupPending = !cleared,
                        error = if (cleared) null else
                            "本机保存的登录状态未能清除，请重试退出。",
                    )
                }
                return@execute
            }
            emit {
                it.copy(
                    phase = AccountPhase.RESTORING,
                    rememberedEmail = stored.email,
                    error = null,
                )
            }
            try {
                val tokens = refreshTokens(stored.authKind, stored.refreshToken)
                acceptTokens(tokens, stored.email, stored.rememberMe, stored.authKind)
                val id = api.accountId(accessToken!!)
                if (gen != generation.get()) return@execute
                finishSignIn(id, stored.email, stored.rememberMe, gen)
            } catch (e: AccountException) {
                if (gen != generation.get()) return@execute
                clearMemorySession()
                if (e.kind == AccountErrorKind.NETWORK) {
                    // Keep the stored session: a network blip must not
                    // log the user out. They can retry restore.
                    emit {
                        it.copy(
                            phase = AccountPhase.SIGNED_OUT,
                            rememberedEmail = stored.email,
                            error = "恢复登录失败：${e.message}可点“恢复登录”重试。",
                        )
                    }
                } else {
                    val cleared = clearStoreVerified()
                    emit {
                        it.copy(
                            phase = AccountPhase.SIGNED_OUT,
                            rememberedEmail = stored.email,
                            notice = "登录已过期，请重新登录。",
                            logoutCleanupPending = !cleared,
                            error = if (cleared) null else
                                "本机保存的登录状态未能清除，请重试退出。",
                        )
                    }
                }
            }
        }
    }

    fun login(rawIdentity: String, password: String, remember: Boolean) {
        if (configError != null) {
            emit { it.copy(error = configError, notice = null) }
            return
        }
        // Production identity is an email; isolated identity is the
        // iso-login test username. Same field, different label.
        val loginIdentity = rawIdentity.trim()
        if (loginIdentity.isBlank() || password.isEmpty()) {
            emit {
                it.copy(
                    error = if (config.isolated) {
                        "请输入隔离用户名和密码。"
                    } else {
                        "请输入邮箱和密码。"
                    },
                    notice = null,
                )
            }
            return
        }
        val gen = generation.incrementAndGet()
        cancelWebLoginLocked()
        revokeWebSessionAsync(authKind, refreshToken)
        // Switching accounts: drop every trace of the previous account
        // before the new login starts.
        clearMemorySession()
        rawSubProxies = emptyMap()
        nodeEndpoints = emptyMap()
        emit {
            it.copy(
                phase = AccountPhase.SIGNING_IN,
                source = NodeSource.ACCOUNT,
                subLinkImporting = false,
                webLoginWaiting = false,
                email = null,
                subscription = null,
                nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                nodePrefs = null,
                lastSyncEpochMs = null,
                error = null,
                notice = null,
            )
        }
        executor.execute {
            try {
                when (val outcome = auth.login(loginIdentity, password)) {
                    is AuthOutcome.TotpRequired -> {
                        if (gen != generation.get()) return@execute
                        pendingTotp = outcome
                        pendingRememberMe = remember
                        emit {
                            it.copy(
                                phase = AccountPhase.TOTP_REQUIRED,
                                email = loginIdentity,
                            )
                        }
                    }
                    is AuthOutcome.Authenticated -> {
                        acceptTokens(outcome.tokens, loginIdentity, remember)
                        val id = api.accountId(accessToken!!)
                        if (gen != generation.get()) return@execute
                        finishSignIn(id, loginIdentity, remember, gen)
                    }
                }
            } catch (e: AccountException) {
                if (gen != generation.get()) return@execute
                clearMemorySession()
                emit {
                    it.copy(
                        phase = AccountPhase.SIGNED_OUT,
                        rememberedEmail = loginIdentity,
                        error = e.message,
                    )
                }
            }
        }
    }

    fun submitTotp(code: String) {
        val pending = pendingTotp ?: return
        val trimmed = code.trim()
        if (trimmed.isBlank()) {
            emit { it.copy(error = "请输入动态验证码。") }
            return
        }
        val gen = generation.get()
        emit { it.copy(phase = AccountPhase.SIGNING_IN, error = null) }
        executor.execute {
            try {
                val tokens = auth.totp(pending.cognitoSession, pending.username, trimmed)
                pendingTotp = null
                acceptTokens(tokens, pending.username, pendingRememberMe)
                val id = api.accountId(accessToken!!)
                if (gen != generation.get()) return@execute
                finishSignIn(id, pending.username, pendingRememberMe, gen)
            } catch (e: AccountException) {
                if (gen != generation.get()) return@execute
                clearMemorySession()
                emit {
                    it.copy(
                        phase = if (e.kind == AccountErrorKind.TOTP_FAILED) {
                            AccountPhase.TOTP_REQUIRED
                        } else {
                            AccountPhase.SIGNED_OUT
                        },
                        error = e.message,
                    )
                }
            }
        }
    }

    fun cancelTotp() {
        pendingTotp = null
        generation.incrementAndGet()
        clearMemorySession()
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_OUT,
                email = null,
                error = null,
            )
        }
    }

    /**
     * Local sign-out: clears the stored session, node prefs and all
     * in-memory caches. No verified server revocation endpoint exists
     * for native clients, so the server account is untouched.
     */
    fun logout() {
        if (state.source == NodeSource.SUBSCRIPTION_LINK && state.signedIn) {
            clearSubLink()
            return
        }
        generation.incrementAndGet()
        cancelWebLoginLocked()
        rawSubProxies = emptyMap()
        nodeEndpoints = emptyMap()
        val remembered = email ?: state.rememberedEmail
        // Capture the web session to revoke before the local
        // clear: in-memory first, else the stored session (retry
        // logout after a failed clear). Local logout never waits
        // on the network; revoke is best-effort afterwards.
        val storedForRevoke = if (refreshToken == null) {
            runCatching { store.loadSession() }.getOrNull()
        } else {
            null
        }
        val revokeKind = if (refreshToken != null) {
            authKind
        } else {
            storedForRevoke?.authKind ?: AuthKind.COGNITO
        }
        val revokeRefresh = refreshToken ?: storedForRevoke?.refreshToken
        clearMemorySession()
        pendingTotp = null
        val cleared = clearStoreVerified()
        emit {
            AccountUiState(
                phase = AccountPhase.SIGNED_OUT,
                rememberedEmail = remembered,
                // No logout receipt: the login form must not
                // expose clear bookkeeping (Yi 2026-12-22).
                notice = null,
                error = if (cleared) {
                    null
                } else {
                    "已退出登录，但本机保存的登录状态未能清除。" +
                        "已阻止下次启动自动恢复旧账号，" +
                        "请重试退出或手动删除本机数据。"
                },
                secureStoreLabel = store.protectionLabel,
                persistentSessionAvailable = store.persistentAvailable,
                logoutCleanupPending = !cleared,
                backendBanner = configError ?: config.bannerLabel,
                isolatedMode = config.isolated && configError == null,
                hasSubLink = storedHasSubLink(),
            )
        }
        revokeWebSessionAsync(revokeKind, revokeRefresh)
    }

    /**
     * Clear the secure store and verify by reading back. A store can
     * throw or silently fail to delete; either way the caller must not
     * claim the session is gone while it can still be restored.
     */
    private fun clearStoreVerified(): Boolean {
        // Tombstone first: if deletion then fails, restore is still
        // blocked. Verification is by presence, not readability — a
        // locked/unreadable file is present, never "cleared".
        runCatching { store.markLoggedOut() }
        repeat(2) {
            runCatching { store.clearAll() }
            val sessionGone = runCatching { store.hasStoredSession() }
                .getOrDefault(true).not()
            val prefsGone = runCatching { store.hasStoredNodePrefs() }
                .getOrDefault(true).not()
            if (sessionGone && prefsGone) return true
        }
        return false
    }

    private fun combineNotice(warning: String?, other: String?): String? =
        listOfNotNull(warning, other).joinToString(" ").ifBlank { null }

    /**
     * Manual sync of subscription + nodes (also used after sign-in
     * and on window re-activation after a web trip). Repeat calls
     * while a sync is already in flight merge into that request
     * instead of queueing duplicates.
     */
    fun sync() {
        if (state.syncing || state.subLinkImporting) return
        if (state.source == NodeSource.SUBSCRIPTION_LINK) {
            val stored = runCatching { store.loadSubLink() }.getOrNull()
                ?: return
            val gen = generation.get()
            executor.execute {
                syncSubLinkLocked(gen, stored.url, saveAsActive = true)
            }
            return
        }
        if (accountId == null) return
        val gen = generation.get()
        executor.execute { syncLocked(gen) }
    }

    fun selectNode(nodeId: String) {
        val node = state.nodes.firstOrNull { it.id == nodeId } ?: return
        if (!node.selectable) return
        val prefs = (state.nodePrefs ?: return).withSelection(node)
        savePrefsForSource(prefs)
        emit { it.copy(nodePrefs = prefs, notice = null) }
    }

    fun toggleFavorite(nodeId: String) {
        val prefs = (state.nodePrefs ?: return).withFavoriteToggled(nodeId)
        savePrefsForSource(prefs)
        emit { it.copy(nodePrefs = prefs) }
    }

    /**
     * Measure every selectable node's real latency concurrently
     * (Yi 2026-12-22). Results land per node as probes finish;
     * nodes without a probe endpoint stay untested (—). A new run,
     * a sync, or an identity switch invalidates in-flight results
     * via [latencyRun] / generation, so stale numbers never render
     * against a different node list.
     */
    fun testNodeLatency() {
        val current = state
        if (!current.signedIn || current.latencyTesting) return
        val endpoints = HashMap<String, NodeEndpoint>()
        for (node in current.nodes) {
            if (!node.selectable) continue
            val endpoint = nodeEndpoints[node.id]
                ?: rawSubProxies[node.id]?.let {
                    NodeEndpoint(it.protocol, it.server, it.port)
                }
            if (endpoint != null) endpoints[node.id] = endpoint
        }
        if (endpoints.isEmpty()) return
        val run = latencyRun.incrementAndGet()
        val gen = generation.get()
        emit {
            it.copy(
                latencyTesting = true,
                nodeLatency = endpoints.keys.associateWith {
                    NodeLatency.Testing
                },
            )
        }
        val pool = Executors.newFixedThreadPool(
            // 4 concurrent nodes: each probe races several
            // interface attempts plus a fallback, so wider
            // concurrency flooded NAT/DNS and inflated UDP
            // replies to seconds (Yi 2026-12-23).
            minOf(4, endpoints.size),
        ) { r ->
            Thread(r, "flylink-latency-probe").apply { isDaemon = true }
        }
        var remaining = endpoints.size
        for ((nodeId, endpoint) in endpoints) {
            pool.execute {
                val result = try {
                    latencyProbe(endpoint)
                } catch (e: Exception) {
                    NodeLatency.Failed
                }
                synchronized(latencyRun) {
                    if (run != latencyRun.get() ||
                        gen != generation.get()
                    ) {
                        return@synchronized
                    }
                    remaining--
                    val done = remaining == 0
                    emit {
                        it.copy(
                            nodeLatency = if (
                                it.nodes.any { n -> n.id == nodeId }
                            ) {
                                it.nodeLatency + (nodeId to result)
                            } else {
                                it.nodeLatency
                            },
                            latencyTesting = !done,
                        )
                    }
                }
            }
        }
        pool.shutdown()
    }

    fun openPortal(destination: PortalDestination) {
        // Isolated mode without an isolated Portal origin: block
        // instead of leaking a commercial/account flow to production.
        val origin = config.portalWebOrigin
        if (origin == null) {
            emit {
                it.copy(
                    error = "隔离模式未配置隔离用户中心，已阻止打开生产用户中心。" +
                        "请设置 FLYLINK_ISOLATED_PORTAL_WEB_ORIGIN 后重启。",
                )
            }
            return
        }
        val url = destination.urlFor(origin)
        runCatching { openUrl(url) }
            .onFailure {
                emit { it.copy(error = "无法打开浏览器，请手动访问 $url") }
            }
    }

    /**
     * "通过 FlinkVPN 登录": open the Portal confirm page in the
     * browser and wait for the loopback callback (5min, cancellable),
     * then redeem and sign in with authKind=web, remembered by
     * default like the web sign-in. Runs on its own thread: the
     * wait must not block the single-threaded account executor.
     * Isolated mode does not offer web login at all — it must
     * never point at the production Portal.
     */
    fun loginWithWeb() {
        if (configError != null) {
            emit { it.copy(error = configError, notice = null) }
            return
        }
        if (config.isolated) {
            emit {
                it.copy(
                    error = "隔离模式不启用网页登录，请使用隔离账号登录。",
                    notice = null,
                )
            }
            return
        }
        val origin = config.portalWebOrigin
        if (origin == null) {
            emit {
                it.copy(
                    error = "用户中心地址未配置，网页登录不可用，" +
                        "请先用邮箱和密码登录。",
                    notice = null,
                )
            }
            return
        }
        if (state.webLoginWaiting) return
        if (webLoginActive) {
            // Previous attempt cancelled but its thread has not
            // finished tearing down; a second loopback/browser
            // must not race it.
            emit {
                it.copy(
                    notice = "正在取消上一次网页登录，请稍后再试。",
                    error = null,
                )
            }
            return
        }
        val gen = generation.incrementAndGet()
        revokeWebSessionAsync(authKind, refreshToken)
        clearMemorySession()
        pendingTotp = null
        rawSubProxies = emptyMap()
        nodeEndpoints = emptyMap()
        emit {
            it.copy(
                phase = AccountPhase.SIGNING_IN,
                source = NodeSource.ACCOUNT,
                subLinkImporting = false,
                webLoginWaiting = true,
                email = null,
                subscription = null,
                nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                nodePrefs = null,
                lastSyncEpochMs = null,
                error = null,
                notice = "请在浏览器打开的用户中心确认登录，" +
                    "确认后自动回到这里（5 分钟内有效）。",
            )
        }
        webLoginActive = true
        Thread({
            try {
                val session = webLoginRunner.run(origin, openUrl)
                if (gen != generation.get()) {
                    // Superseded (cancel / password login / logout)
                    // while waiting: the redeemed session must not
                    // linger server-side unowned.
                    runCatching {
                        session.tokens.refreshToken?.let(webLogin::revoke)
                    }
                    return@Thread
                }
                acceptTokens(session.tokens, session.email, true, AuthKind.WEB)
                val id = api.accountId(accessToken!!)
                if (id != session.accountId) {
                    runCatching {
                        session.tokens.refreshToken?.let(webLogin::revoke)
                    }
                    throw AccountException.protocol()
                }
                if (gen != generation.get()) {
                    runCatching {
                        session.tokens.refreshToken?.let(webLogin::revoke)
                    }
                    return@Thread
                }
                finishSignIn(id, session.email, true, gen)
            } catch (e: AccountException) {
                if (gen != generation.get()) return@Thread
                clearMemorySession()
                emit {
                    it.copy(
                        phase = AccountPhase.SIGNED_OUT,
                        webLoginWaiting = false,
                        rememberedEmail = it.rememberedEmail,
                        error = e.message,
                        notice = null,
                    )
                }
            } catch (_: Exception) {
                if (gen != generation.get()) return@Thread
                clearMemorySession()
                emit {
                    it.copy(
                        phase = AccountPhase.SIGNED_OUT,
                        webLoginWaiting = false,
                        error = "网页登录失败，请重试或用邮箱和密码登录。",
                        notice = null,
                    )
                }
            } finally {
                webLoginActive = false
            }
        }, "flylink-web-login").apply { isDaemon = true }.start()
    }

    /** Cancel a waiting web-login attempt; the loopback closes. */
    fun cancelWebLogin() {
        if (!state.webLoginWaiting) return
        generation.incrementAndGet()
        cancelWebLoginLocked()
        clearMemorySession()
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_OUT,
                webLoginWaiting = false,
                error = null,
                notice = "已取消网页登录。",
            )
        }
    }

    private fun cancelWebLoginLocked() {
        runCatching { webLoginRunner.cancel() }
    }

    /** Best-effort server revoke of a web session; never blocks UI. */
    private fun revokeWebSessionAsync(kind: AuthKind, refresh: String?) {
        if (kind != AuthKind.WEB || refresh.isNullOrBlank()) return
        executor.execute {
            runCatching { webLogin.revoke(refresh) }
        }
    }

    /** Refresh dispatch: each authKind only to its own endpoint. */
    private fun refreshTokens(kind: AuthKind, refresh: String): AuthTokens =
        if (kind == AuthKind.WEB) {
            webLogin.refresh(refresh)
        } else {
            auth.refresh(refresh)
        }


    // --- subscription-link mode ---------------------------------------
    //
    // Identity rules: importing a link switches the node source to
    // the link and drops the in-memory account session, but the
    // stored account session and its prefs are untouched (and vice
    // versa). The link itself is only ever read from the secure
    // store, fetched, and handed to the parser — never logged,
    // never shown back, never put in UI state.

    /**
     * Import a pasted link: fetch, parse, persist, enter nodes.
     * Independent of the FlyLink backend config: a misconfigured
     * isolation backend blocks account login, never the user's own
     * subscription link.
     */
    fun importSubLink(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isEmpty()) {
            emit {
                it.copy(
                    source = NodeSource.SUBSCRIPTION_LINK,
                    error = SubLinkErrorKind.INVALID_LINK.plainMessage,
                    notice = null,
                )
            }
            return
        }
        val gen = generation.incrementAndGet()
        cancelWebLoginLocked()
        clearMemorySession()
        pendingTotp = null
        rawSubProxies = emptyMap()
        nodeEndpoints = emptyMap()
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_OUT,
                source = NodeSource.SUBSCRIPTION_LINK,
                subLinkImporting = true,
                email = null,
                subscription = null,
                nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                nodePrefs = null,
                lastSyncEpochMs = null,
                lastSyncLabel = null,
                error = null,
                notice = null,
            )
        }
        executor.execute {
            syncSubLinkLocked(gen, url, saveAsActive = true, isImport = true)
        }
    }

    /** Re-enter a previously stored link without re-pasting it. */
    fun restoreSavedSubLink() {
        val stored = runCatching { store.loadSubLink() }.getOrNull()
        if (stored == null) {
            emit {
                it.copy(
                    source = NodeSource.SUBSCRIPTION_LINK,
                    hasSubLink = false,
                    error = "本机没有保存的订阅链接，请粘贴链接导入。",
                )
            }
            return
        }
        val gen = generation.incrementAndGet()
        clearMemorySession()
        pendingTotp = null
        rawSubProxies = emptyMap()
        nodeEndpoints = emptyMap()
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_OUT,
                source = NodeSource.SUBSCRIPTION_LINK,
                subLinkImporting = true,
                hasSubLink = true,
                email = null,
                subscription = null,
                nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                nodePrefs = null,
                error = null,
                notice = null,
            )
        }
        executor.execute {
            syncSubLinkLocked(gen, stored.url, saveAsActive = true, isImport = true)
        }
    }

    /**
     * Clear the subscription link and its prefs. The account
     * session (stored or remembered) is not touched. Caller
     * disconnects the engine first when connected.
     */
    fun clearSubLink() {
        generation.incrementAndGet()
        rawSubProxies = emptyMap()
        nodeEndpoints = emptyMap()
        var cleared = true
        runCatching { store.clearSubLink() }.onFailure { cleared = false }
        runCatching { store.clearSubLinkNodePrefs() }.onFailure { cleared = false }
        val stillStored = storedHasSubLink()
        emit {
            AccountUiState(
                phase = AccountPhase.SIGNED_OUT,
                rememberedEmail = it.rememberedEmail,
                source = NodeSource.SUBSCRIPTION_LINK,
                hasSubLink = stillStored,
                notice = null,
                error = if (cleared && !stillStored) {
                    null
                } else {
                    "已退出订阅模式，但本机保存的订阅链接未能清除，请重试。"
                },
                secureStoreLabel = store.protectionLabel,
                persistentSessionAvailable = store.persistentAvailable,
                backendBanner = configError ?: config.bannerLabel,
                isolatedMode = config.isolated && configError == null,
            )
        }
    }

    /**
     * Local connect intent for the engine controller, or null when
     * not in subscription-link mode. Resolves the selected node's
     * endpoint (public addresses only) and builds the single-node
     * projection. Throws IllegalStateException with a plain message
     * when the selected node cannot connect right now; the caller
     * surfaces it as a node failure, never a fake connection.
     */
    fun localConnectIntent(
        split: com.flylink.shared.core.routing.SplitSettings =
            com.flylink.shared.core.routing.SplitSettings.default(),
        killSwitch: Boolean = false,
    ): LocalConnectIntent? {
        if (!state.subLinkMode) return null
        val selectedId = state.nodePrefs?.selectedNodeId
            ?: throw IllegalStateException("请先选择一个节点，再点连接。")
        val node = state.nodes.firstOrNull { it.id == selectedId }
            ?: throw IllegalStateException("所选节点已失效，请同步订阅后重新选择。")
        val raw = rawSubProxies[selectedId]
            ?: throw IllegalStateException(
                "这个节点暂时不能连接，请同步订阅后重试或换一个节点。",
            )
        val endpoint = resolvePublicEndpoint(raw.server)
            ?: throw IllegalStateException(
                "连不上所选节点（地址解析失败），请换一个节点或稍后重试。",
            )
        val projection = try {
            buildSubLinkProjection(raw, endpoint, split, killSwitch)
        } catch (e: com.flylink.shared.core.routing.SplitRoutingException) {
            throw IllegalStateException(
                "分流规则有问题，当前未连接，请到节点页检查分流设置后重试。",
            )
        }
        return LocalConnectIntent(
            nodeName = node.name,
            projection = projection.toByteArray(Charsets.UTF_8),
        )
    }

    private fun resolvePublicEndpoint(server: String): String? {
        val addresses = try {
            InetAddress.getAllByName(server)
        } catch (e: Exception) {
            return null
        }
        fun public(addr: InetAddress): Boolean =
            !addr.isLoopbackAddress && !addr.isSiteLocalAddress &&
                !addr.isLinkLocalAddress && !addr.isMulticastAddress &&
                !addr.isAnyLocalAddress
        val chosen = addresses.firstOrNull { it is java.net.Inet4Address && public(it) }
            ?: addresses.firstOrNull { public(it) }
            ?: return null
        return chosen.hostAddress
    }

    private fun storedHasSubLink(): Boolean =
        runCatching { store.hasStoredSubLink() }.getOrDefault(false)

    private fun savePrefsForSource(prefs: NodePrefs) {
        runCatching {
            if (state.source == NodeSource.SUBSCRIPTION_LINK) {
                store.saveSubLinkNodePrefs(prefs)
            } else {
                store.saveNodePrefs(prefs)
            }
        }
    }

    private fun subLinkPrefsId(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
        return "sublink:" + digest.joinToString("") { "%02x".format(it) }
            .take(16)
    }

    private fun syncTimeLabel(epochMs: Long): String =
        DateTimeFormatter.ofPattern("HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(epochMs))

    /**
     * Fetch + parse + apply one subscription artifact. On import /
     * restore a failure lands signed-out with the plain reason and
     * the previously stored link (if any) is left untouched; on a
     * manual sync of a live identity the previous nodes stay usable
     * and the failure is reported alongside them.
     */
    private fun syncSubLinkLocked(
        gen: Long,
        url: String,
        saveAsActive: Boolean,
        isImport: Boolean = false,
    ) {
        val keepExisting = state.subLinkMode && state.nodes.isNotEmpty()
        if (!isImport) {
            emit { it.copy(syncing = true, error = null) }
        }
        val imported = try {
            val artifact = subLinkFetcher.fetch(url)
            parseSubscriptionLinkArtifact(artifact)
        } catch (e: SubLinkException) {
            if (gen != generation.get()) return
            emitSubLinkFailure(e.kind.plainMessage, keepExisting)
            return
        } catch (e: Exception) {
            if (gen != generation.get()) return
            emitSubLinkFailure(
                SubLinkErrorKind.FETCH_FAILED.plainMessage, keepExisting,
            )
            return
        }
        if (gen != generation.get()) return
        if (imported.nodes.isEmpty()) {
            emitSubLinkFailure(
                SubLinkErrorKind.NO_NODES.plainMessage, keepExisting,
            )
            return
        }
        if (imported.connectableCount == 0) {
            emitSubLinkFailure(
                SubLinkErrorKind.ALL_UNSUPPORTED.plainMessage, keepExisting,
            )
            return
        }
        // Only a link that actually produced connectable nodes is
        // persisted (a failed replace keeps the old link working).
        var saveWarning: String? = null
        if (saveAsActive) {
            val saved = runCatching {
                store.saveSubLink(
                    StoredSubLink(url, nowMs(), active = true),
                )
                store.loadSubLink()?.url == url
            }.getOrDefault(false)
            if (!saved) {
                saveWarning = "节点已导入，但链接保存失败，重启后需要重新导入。"
            }
        }
        val prefsId = subLinkPrefsId(url)
        val basePrefs = state.nodePrefs?.takeIf { it.accountId == prefsId }
            ?: runCatching { store.loadSubLinkNodePrefs() }.getOrNull()
                ?.takeIf { it.accountId == prefsId }
            ?: NodePrefs(accountId = prefsId)
        val reconciled = reconcileNodePrefs(basePrefs, imported.nodes)
        runCatching { store.saveSubLinkNodePrefs(reconciled.prefs) }
        rawSubProxies = imported.rawByNodeId
        // Preserve measured latency across sync (Yi 2026-12-23):
        // results were cleared to — seconds after testing.
        val now = nowMs()
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_IN,
                source = NodeSource.SUBSCRIPTION_LINK,
                hasSubLink = storedHasSubLink(),
                subLinkImporting = false,
                syncing = false,
                email = null,
                subscription = null,
                nodes = imported.nodes,
                nodePrefs = reconciled.prefs,
                nodeLatency = it.nodeLatency.filterKeys { id ->
                    imported.nodes.any { n -> n.id == id }
                },
                latencyTesting = it.latencyTesting,
                lastSyncEpochMs = now,
                lastSyncLabel = syncTimeLabel(now),
                error = null,
                // No import receipt ("已导入 N 个节点…"): Yi
                // 2026-12-22 — that count is internal bookkeeping,
                // and the stale notice leaked onto the account
                // login form. Home/nodes already show the real
                // node list and count. Only real warnings surface.
                notice = saveWarning ?: when {
                    reconciled.selectionVanished ->
                        "上次选择的节点「${reconciled.vanishedNodeName ?: "未知"}」" +
                            "已失效，已为你切换到可用节点。"
                    else -> null
                },
            )
        }
    }

    private fun emitSubLinkFailure(message: String, keepExisting: Boolean) {
        emit {
            if (keepExisting) {
                it.copy(
                    syncing = false,
                    subLinkImporting = false,
                    error = "同步失败：$message",
                )
            } else {
                it.copy(
                    phase = AccountPhase.SIGNED_OUT,
                    source = NodeSource.SUBSCRIPTION_LINK,
                    hasSubLink = storedHasSubLink(),
                    syncing = false,
                    subLinkImporting = false,
                    nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                    nodePrefs = null,
                    error = message,
                    notice = null,
                )
            }
        }
    }

    // --- internals -----------------------------------------------------

    private fun acceptTokens(
        tokens: AuthTokens,
        userEmail: String,
        remember: Boolean,
        kind: AuthKind = AuthKind.COGNITO,
    ) {
        accessToken = tokens.accessToken
        accessExpiresAtMs = nowMs() + tokens.expiresInSeconds * 1000
        tokens.refreshToken?.let { refreshToken = it }
        email = userEmail
        rememberMe = remember
        authKind = kind
    }

    private fun finishSignIn(id: String, userEmail: String, remember: Boolean, gen: Long) {
        val previous = runCatching { store.loadSession() }.getOrNull()
        if (previous != null && previous.accountId != id) {
            // Account switch: the previous account's node prefs must
            // never leak into this account.
            runCatching { store.clearNodePrefs() }
        }
        accountId = id
        val persisted = if (config.isolated) {
            // Iso token has no refresh token and must not be
            // remembered: drop any stored session in this namespace
            // (tombstone first) and never warn about a save that was
            // never attempted. Restart/expiry = sign in again.
            runCatching { store.markLoggedOut() }
            runCatching { store.clearSession() }
            true
        } else {
            persistSessionIfRemembered(id, userEmail, remember)
        }
        // Account identity wins now; a stored link stays stored
        // but inactive so the next launch restores the account.
        runCatching { store.loadSubLink() }.getOrNull()?.let { link ->
            if (link.active) {
                runCatching {
                    store.saveSubLink(
                        StoredSubLink(link.url, link.savedAtEpochMs, active = false),
                    )
                }
            }
        }
        val prefs = runCatching { store.loadNodePrefs() }.getOrNull()
            ?.takeIf { it.accountId == id }
            ?: NodePrefs(accountId = id)
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_IN,
                source = NodeSource.ACCOUNT,
                webLoginWaiting = false,
                hasSubLink = storedHasSubLink(),
                email = userEmail,
                rememberedEmail = userEmail,
                nodePrefs = prefs,
                error = null,
                notice = if (!config.isolated && remember && !persisted) {
                    "已登录，但记住登录保存失败，下次启动需要重新登录。"
                } else {
                    null
                },
            )
        }
        syncLocked(gen)
    }

    /**
     * Persist the refresh token when remembered; verified by reading
     * back. Returns false when saving threw or silently did nothing,
     * so the UI can warn instead of promising a remembered login.
     */
    private fun persistSessionIfRemembered(
        id: String,
        userEmail: String,
        remember: Boolean,
    ): Boolean {
        if (!remember) {
            // "记住登录" off: nothing persisted, restart means sign-in.
            // Tombstone first so a failed clear cannot resurrect the
            // previously remembered account.
            runCatching { store.markLoggedOut() }
            runCatching { store.clearSession() }
            return true
        }
        val refresh = refreshToken ?: return false
        val saved = runCatching {
            store.saveSession(
                StoredSession(
                    email = userEmail,
                    accountId = id,
                    refreshToken = refresh,
                    savedAtEpochMs = nowMs(),
                    rememberMe = true,
                    authKind = authKind,
                ),
            )
        }.isSuccess
        if (!saved) return false
        return runCatching { store.loadSession() }.getOrNull()
            ?.let {
                it.accountId == id && it.refreshToken == refresh &&
                    it.authKind == authKind
            } == true
    }

    private fun syncLocked(gen: Long) {
        val id = accountId ?: return
        val priorNotice = state.notice?.takeIf { it.contains("记住登录保存失败") }
        emit { it.copy(syncing = true, error = null) }
        // Stage 1: subscription. A confirmed plan state (expired /
        // exhausted / disabled / none / unknown) is applied on its own;
        // a later node failure must never resurrect "生效中".
        val snapshot = try {
            withFreshAccess { token -> api.subscription(token, nowMs()) }
        } catch (e: AccountException) {
            if (gen != generation.get()) return
            if (e.kind == AccountErrorKind.SESSION_EXPIRED) {
                expireSession()
            } else {
                emit {
                    it.copy(
                        syncing = false,
                        error = "同步失败：${e.message}",
                        // Sync failure outranks any stale plan notice
                        // (e.g. previous "暂无套餐" purchase prompt);
                        // the persistence warning stays visible.
                        notice = priorNotice,
                    )
                }
            }
            return
        }
        if (gen != generation.get()) return
        val planState = snapshot.state
        val usable = snapshot.usable
        if (!usable) {
            // No usable plan: nodes are not fetched and any previous
            // list/selection is cleared, whatever the node API would do.
            val basePrefs = state.nodePrefs?.takeIf { it.accountId == id }
                ?: NodePrefs(accountId = id)
            val reconciled = reconcileNodePrefs(basePrefs, emptyList())
            runCatching { store.saveNodePrefs(reconciled.prefs) }
            nodeEndpoints = emptyMap()
            emit {
                it.copy(
                    subscription = snapshot,
                    nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                    nodePrefs = reconciled.prefs,
                    syncing = false,
                    lastSyncEpochMs = nowMs(),
                    error = null,
                    notice = combineNotice(priorNotice, when (planState) {
                        com.flylink.shared.core.account.PlanState.NONE ->
                            "当前账号暂无套餐，可到用户中心购买后手动同步。"
                        com.flylink.shared.core.account.PlanState.UNKNOWN ->
                            "套餐状态暂时无法确认，请稍后手动同步；" +
                                "确认前请勿重复购买。"
                        else ->
                            "套餐${snapshot.stateLabel()}，节点已不可用。" +
                                "可到用户中心处理后手动同步。"
                    }),
                )
            }
            return
        }
        // Stage 2: nodes for a usable plan. Failure keeps the fresh
        // subscription and the previous node list, with an honest error.
        val fetched = try {
            withFreshAccess { token -> api.nodes(token, nowMs(), snapshot.planId) }
        } catch (e: AccountException) {
            if (gen != generation.get()) return
            if (e.kind == AccountErrorKind.SESSION_EXPIRED) {
                expireSession()
            } else {
                // Plan changed (A -> B) but B's nodes failed to sync:
                // A's nodes/selection are unconfirmed for B and must
                // not stay selectable. Same-plan failure keeps them.
                val previousPlanId = state.subscription?.planId
                val planChanged = previousPlanId != null &&
                    previousPlanId != snapshot.planId
                if (planChanged) {
                    val basePrefs = state.nodePrefs
                        ?.takeIf { it.accountId == id }
                        ?: NodePrefs(accountId = id)
                    val reconciled = reconcileNodePrefs(basePrefs, emptyList())
                    runCatching { store.saveNodePrefs(reconciled.prefs) }
                    emit {
                        it.copy(
                            subscription = snapshot,
                            nodes = emptyList(),
                nodeLatency = emptyMap(),
                latencyTesting = false,
                            nodePrefs = reconciled.prefs,
                            syncing = false,
                            lastSyncEpochMs = nowMs(),
                            error = "节点同步失败：${e.message}",
                            notice = combineNotice(
                                priorNotice,
                                "套餐已变更，旧节点已停用，" +
                                    "同步成功后重新选择节点。",
                            ),
                        )
                    }
                } else {
                    emit {
                        it.copy(
                            subscription = snapshot,
                            syncing = false,
                            lastSyncEpochMs = nowMs(),
                            error = "节点同步失败：${e.message}",
                            notice = priorNotice,
                        )
                    }
                }
            }
            return
        }
        if (gen != generation.get()) return
        val nodes = fetched.nodes
        nodeEndpoints = fetched.endpointsByNodeId
        // Preserve measured latency across sync (Yi 2026-12-23).
        val basePrefs = state.nodePrefs?.takeIf { it.accountId == id }
            ?: NodePrefs(accountId = id)
        val reconciled = reconcileNodePrefs(basePrefs, nodes)
        runCatching { store.saveNodePrefs(reconciled.prefs) }
        val hasSelectable = nodes.any { it.selectable }
        emit {
            it.copy(
                subscription = snapshot,
                nodes = nodes,
                nodePrefs = reconciled.prefs,
                nodeLatency = it.nodeLatency.filterKeys { id ->
                    nodes.any { n -> n.id == id }
                },
                latencyTesting = it.latencyTesting,
                syncing = false,
                lastSyncEpochMs = nowMs(),
                error = null,
                notice = combineNotice(priorNotice, when {
                    reconciled.selectionVanished && hasSelectable ->
                        "上次选择的节点「${reconciled.vanishedNodeName ?: "未知"}」" +
                            "已失效，已为你切换到可用节点。"
                    reconciled.selectionVanished ->
                        "上次选择的节点「${reconciled.vanishedNodeName ?: "未知"}」" +
                            "已失效，当前没有可用节点，可稍后手动同步。"
                    nodes.isEmpty() ->
                        "服务器暂未下发节点，当前没有可用节点，" +
                            "可稍后手动同步或到用户中心查看。"
                    else -> null
                }),
            )
        }
    }

    /** Run an API call, refreshing the access token once on 401. */
    private fun <T> withFreshAccess(call: (String) -> T): T {
        ensureAccessToken()
        val token = accessToken ?: throw AccountException.sessionExpired()
        return try {
            call(token)
        } catch (e: AccountException) {
            if (e.kind != AccountErrorKind.SESSION_EXPIRED) throw e
            refreshAccessToken(force = true)
            val renewed = accessToken ?: throw AccountException.sessionExpired()
            if (renewed == token) throw e
            call(renewed)
        }
    }

    private fun ensureAccessToken() {
        if (accessToken != null && nowMs() < accessExpiresAtMs - 30_000) return
        refreshAccessToken(force = false)
    }

    private fun refreshAccessToken(force: Boolean) {
        if (!force && accessToken != null && nowMs() < accessExpiresAtMs - 30_000) return
        val refresh = refreshToken ?: throw AccountException.sessionExpired()
        val tokens = refreshTokens(authKind, refresh)
        val userEmail = email ?: ""
        acceptTokens(tokens, userEmail, rememberMe, authKind)
        // Rotation: persist the newest refresh token when remembered.
        accountId?.let { persistSessionIfRemembered(it, userEmail, rememberMe) }
    }

    private fun expireSession() {
        generation.incrementAndGet()
        val remembered = email ?: state.rememberedEmail
        clearMemorySession()
        pendingTotp = null
        val cleared = clearStoreVerified()
        emit {
            AccountUiState(
                phase = AccountPhase.SIGNED_OUT,
                rememberedEmail = remembered,
                notice = "登录已过期，请重新登录。",
                error = if (cleared) null else
                    "本机保存的登录状态未能清除，请重试或手动删除本机数据。",
                secureStoreLabel = store.protectionLabel,
                persistentSessionAvailable = store.persistentAvailable,
                logoutCleanupPending = !cleared,
                backendBanner = configError ?: config.bannerLabel,
                isolatedMode = config.isolated && configError == null,
                hasSubLink = storedHasSubLink(),
            )
        }
    }

    private fun clearMemorySession() {
        accessToken = null
        accessExpiresAtMs = 0
        refreshToken = null
        accountId = null
        email = null
        authKind = AuthKind.COGNITO
    }

    companion object {
        /**
         * Wiring for the resolved backend config (production by
         * default; isolated only when explicitly opted in). Session
         * storage is namespaced per backend. With [configError] the
         * controller still renders, but login/restore stay blocked
         * and nothing falls back to production.
         */
        fun create(
            openUrl: (String) -> Unit,
            onState: (AccountUiState) -> Unit,
            config: DesktopBackendConfig = DesktopBackendConfig.production(),
            configError: String? = null,
        ): AccountController = AccountController(
            // Isolated mode signs in via iso-login only; production
            // keeps the Cognito gateway, byte-for-byte.
            auth = if (config.usesIsoLogin) {
                IsoLoginAuthGateway(config = config)
            } else {
                HttpsCognitoAuthGateway(config = config)
            },
            api = HttpPortalApi(config = config),
            store = DpapiSecureSessionStore.create(config.storageNamespace),
            openUrl = openUrl,
            onState = onState,
            config = config,
            configError = configError,
        )

        /** Subscription placeholder type re-export for UI convenience. */
        val emptySubscription: SubscriptionSnapshot = SubscriptionSnapshot.NONE
    }
}

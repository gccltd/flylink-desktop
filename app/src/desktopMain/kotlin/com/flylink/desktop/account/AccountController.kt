package com.flylink.desktop.account

import com.flylink.desktop.AccountCenterState
import com.flylink.desktop.AccountPhase
import com.flylink.desktop.CenterSection
import com.flylink.desktop.GIFTCARD_CODE_PATTERN
import com.flylink.desktop.GiftClaim
import com.flylink.desktop.GiftPurchaseResult
import com.flylink.desktop.AccountUiState
import com.flylink.desktop.NodeSource
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.PortalConfig
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.RawSubProxy
import com.flylink.shared.core.account.SecureSessionStore
import com.flylink.shared.core.account.StoredCommerceIntent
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
    // Null only in unit tests that do not exercise the center:
    // production wiring (create) always passes the real client,
    // so tests never touch the network by accident.
    private val centerApi: AccountCenterApi? = null,
) {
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
    private var accessToken: String? = null
    private var accessExpiresAtMs: Long = 0
    private var refreshToken: String? = null
    private var accountId: String? = null
    private var email: String? = null
    private var rememberMe: Boolean = true
    private var pendingTotp: AuthOutcome.TotpRequired? = null
    private var pendingRememberMe: Boolean = true

    // Account-center pagination cursors + recharge polling.
    private var commerceCursor: Pair<String?, String?> = null to null
    private var ledgerCursor: Pair<String?, String?> = null to null
    private val pollExecutor =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "flylink-recharge-poll").apply { isDaemon = true }
        }
    @Volatile
    private var pollTask: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile
    private var pollingOrderRef: String? = null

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
                val tokens = auth.refresh(stored.refreshToken)
                acceptTokens(tokens, stored.email, stored.rememberMe)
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
        // Switching accounts: drop every trace of the previous account
        // before the new login starts.
        clearMemorySession()
        rawSubProxies = emptyMap()
        emit {
            it.copy(
                phase = AccountPhase.SIGNING_IN,
                source = NodeSource.ACCOUNT,
                subLinkImporting = false,
                email = null,
                subscription = null,
                nodes = emptyList(),
                nodePrefs = null,
                lastSyncEpochMs = null,
                error = null,
                notice = null,
                center = AccountCenterState(),
            )
        }
        stopRechargePolling()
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
        stopRechargePolling()
        if (state.source == NodeSource.SUBSCRIPTION_LINK && state.signedIn) {
            clearSubLink()
            return
        }
        generation.incrementAndGet()
        rawSubProxies = emptyMap()
        val remembered = email ?: state.rememberedEmail
        clearMemorySession()
        pendingTotp = null
        val cleared = clearStoreVerified()
        emit {
            AccountUiState(
                phase = AccountPhase.SIGNED_OUT,
                rememberedEmail = remembered,
                notice = if (cleared) {
                    "已退出登录，本机保存的登录状态和节点记录已清除。"
                } else {
                    null
                },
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

    /** Manual sync of subscription + nodes (also used after sign-in). */
    fun sync() {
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
        executor.execute {
            syncLocked(gen)
            loadCenterLocked(gen)
        }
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
        clearMemorySession()
        pendingTotp = null
        rawSubProxies = emptyMap()
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_OUT,
                source = NodeSource.SUBSCRIPTION_LINK,
                subLinkImporting = true,
                email = null,
                subscription = null,
                nodes = emptyList(),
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
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_OUT,
                source = NodeSource.SUBSCRIPTION_LINK,
                subLinkImporting = true,
                hasSubLink = true,
                email = null,
                subscription = null,
                nodes = emptyList(),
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
                notice = if (cleared && !stillStored) {
                    "订阅链接已清除，本机保存的链接和节点记录已删除。"
                } else {
                    null
                },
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
            buildSubLinkProjection(raw, endpoint, split)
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
                lastSyncEpochMs = now,
                lastSyncLabel = syncTimeLabel(now),
                error = null,
                notice = saveWarning ?: when {
                    isImport ->
                        "已导入 ${imported.nodes.size} 个节点，选择节点后点连接。"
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
                    nodePrefs = null,
                    error = message,
                    notice = null,
                )
            }
        }
    }


    // --- account center (账户中心全集成) --------------------------------
    //
    // All commercial flows run natively here; nothing jumps to the
    // Portal web UI. Money writes go through [withIntent]: the
    // Idempotency-Key for one user intention is minted once,
    // persisted in the secure store (DPAPI), and reused across
    // timeouts/restarts until the server gives a definitive
    // outcome. Recharge payment is confirmed by polling the order
    // (the create API takes no return URL); a non-terminal order
    // found on load resumes polling, so closing the app mid-payment
    // recovers on next sign-in.

    private fun emitCenter(
        transform: (AccountCenterState) -> AccountCenterState,
    ) {
        emit { it.copy(center = transform(it.center)) }
    }

    /** Load (or refresh) every account-center section. */
    fun loadAccountCenter(force: Boolean = false) {
        if (!state.signedIn || state.subLinkMode || accountId == null) return
        val center = state.center
        if (center.loading.isNotEmpty()) return
        if (!force && center.loadedOnce &&
            center.loadedAtEpochMs != null &&
            nowMs() - center.loadedAtEpochMs < CENTER_STALE_MS
        ) {
            return
        }
        val gen = generation.get()
        executor.execute { loadCenterLocked(gen) }
    }

    private fun requireCenterApi(): AccountCenterApi =
        centerApi ?: throw CenterApiException(
            code = null, httpStatus = 0,
            message = "账户中心暂不可用，请稍后重试。",
            definitive = false,
        )

    private fun loadCenterLocked(gen: Long) {
        if (accountId == null || state.subLinkMode) return
        val api = centerApi ?: return
        emitCenter {
            it.copy(
                loading = CenterSection.entries.toSet(),
                errors = emptyMap(),
            )
        }
        loadCenterSection(gen, CenterSection.OFFERS) {
            val offers = withFreshAccess { token ->
                api.catalogOffers(token)
            }
            emitCenter { it.copy(offers = offers) }
        }
        loadCenterSection(gen, CenterSection.RECHARGE_OFFERS) {
            val offers = withFreshAccess { token ->
                api.rechargeOffers(token)
            }
            emitCenter { it.copy(rechargeOffers = offers) }
        }
        loadCenterSection(gen, CenterSection.WALLET) {
            val wallet = withFreshAccess { token -> api.wallet(token) }
            val ledger = withFreshAccess { token ->
                api.walletLedger(token, null, null)
            }
            ledgerCursor = ledger.nextCursorOccurredAt to
                ledger.nextCursorEntryRef
            emitCenter {
                it.copy(
                    wallet = wallet,
                    ledger = ledger.entries,
                    ledgerHasMore = ledger.nextCursorEntryRef != null,
                )
            }
        }
        loadCenterSection(gen, CenterSection.ORDERS) {
            val commerce = withFreshAccess { token ->
                api.commerceOrders(token, null, null)
            }
            val recharge = withFreshAccess { token ->
                api.rechargeOrders(token)
            }
            commerceCursor = commerce.nextCursorCreatedAt to
                commerce.nextCursorOrderRef
            emitCenter {
                it.copy(
                    commerceOrders = commerce.orders,
                    rechargeOrders = recharge,
                    ordersHasMore = commerce.nextCursorOrderRef != null,
                )
            }
            // Recovery: an unfinished recharge (app closed while
            // paying) resumes its QR + polling on this load.
            val active = recharge.firstOrNull { !it.terminal }
            if (active != null && state.center.activeRecharge == null) {
                emitCenter {
                    it.copy(
                        activeRecharge = active,
                        rechargeQrRows = active.payUrl
                            ?.let { url -> qrRows(url) } ?: emptyList(),
                    )
                }
                startRechargePolling(active.orderRef)
            }
        }
        loadCenterSection(gen, CenterSection.GIFTS) {
            val gifts = withFreshAccess { token -> api.myGifts(token) }
            emitCenter {
                it.copy(
                    myGifts = gifts.items,
                    giftStatsSent = gifts.sent,
                    giftStatsPending = gifts.pending,
                    giftStatsClaimed = gifts.claimed,
                )
            }
        }
        loadCenterSection(gen, CenterSection.REFERRAL) {
            val profile = withFreshAccess { token ->
                api.referralProfile(token)
            }
            emitCenter { it.copy(referralProfile = profile) }
            val performance = withFreshAccess { token ->
                api.referralPerformance(token)
            }
            emitCenter { it.copy(referralPerformance = performance) }
        }
        loadCenterSection(gen, CenterSection.SECURITY) {
            val info = withFreshAccess { token -> auth.securityInfo(token) }
            emitCenter {
                it.copy(
                    security = it.security.copy(
                        emailVerified = info.emailVerified,
                        mfaEnabled = info.mfaEnabled,
                        loaded = true,
                    ),
                )
            }
        }
        if (gen != generation.get()) return
        emitCenter {
            it.copy(loadedOnce = true, loadedAtEpochMs = nowMs())
        }
    }

    private fun loadCenterSection(
        gen: Long,
        section: CenterSection,
        block: () -> Unit,
    ) {
        if (gen != generation.get()) return
        try {
            block()
        } catch (e: AccountException) {
            if (gen != generation.get()) return
            if (e.kind == AccountErrorKind.SESSION_EXPIRED) {
                expireSession()
                return
            }
            emitCenter {
                it.copy(errors = it.errors + (section to e.message.orEmpty()))
            }
        } catch (e: CenterApiException) {
            if (gen != generation.get()) return
            emitCenter {
                it.copy(errors = it.errors + (section to e.message.orEmpty()))
            }
        } catch (_: Exception) {
            if (gen != generation.get()) return
            emitCenter {
                it.copy(
                    errors = it.errors +
                        (section to "加载失败，请点重试。"),
                )
            }
        } finally {
            if (gen == generation.get()) {
                emitCenter { it.copy(loading = it.loading - section) }
            }
        }
    }

    // --- idempotency intents -------------------------------------------

    private fun fingerprintOf(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * The persisted key for this intention, minted and stored on
     * first use. Fails closed when the secure store cannot persist
     * it: a money write without a durable key could double-charge
     * on retry, so it must not start.
     */
    private fun intentKey(scope: String, fingerprint: String): String {
        val id = accountId ?: throw AccountException.sessionExpired()
        val now = nowMs()
        val existing = runCatching { store.loadCommerceIntents() }
            .getOrDefault(emptyList())
            .filter { now - it.createdAtEpochMs < INTENT_TTL_MS }
        val found = existing.firstOrNull {
            it.scope == scope && it.accountId == id &&
                it.fingerprint == fingerprint
        }
        if (found != null) return found.idempotencyKey
        val intent = StoredCommerceIntent(
            scope = scope,
            idempotencyKey = "desktop-${java.util.UUID.randomUUID()}",
            fingerprint = fingerprint,
            accountId = id,
            createdAtEpochMs = now,
        )
        val next = existing.filterNot {
            it.scope == scope && it.accountId == id
        } + intent
        val saved = runCatching { store.saveCommerceIntents(next) }.isSuccess &&
            runCatching { store.loadCommerceIntents() }.getOrDefault(emptyList())
                .any { it.scope == scope && it.accountId == id }
        if (!saved && store.persistentAvailable) {
            throw CenterApiException(
                code = null, httpStatus = 0,
                message = "本机安全存储保存失败，已停止操作以免重复扣费，请重启后重试。",
                definitive = false,
            )
        }
        return intent.idempotencyKey
    }

    private fun clearIntent(scope: String) {
        val id = accountId ?: return
        val existing = runCatching { store.loadCommerceIntents() }
            .getOrDefault(emptyList())
        val next = existing.filterNot {
            it.scope == scope && it.accountId == id
        }
        if (next.size != existing.size) {
            runCatching { store.saveCommerceIntents(next) }
        }
    }

    /**
     * Run one money write under its persisted intent. Success and
     * definitive domain rejections clear the intent; ambiguous
     * failures (network, 5xx, rate limit, session expiry) keep it
     * so the user's retry replays instead of re-charging.
     */
    private fun <T> withIntent(
        scope: String,
        fingerprint: String,
        block: (String) -> T,
    ): T {
        val key = intentKey(scope, fingerprint)
        return try {
            val result = block(key)
            clearIntent(scope)
            result
        } catch (e: CenterApiException) {
            if (e.definitive) clearIntent(scope)
            throw e
        }
    }

    // --- write actions ---------------------------------------------------

    private fun centerWrite(
        action: String,
        block: () -> String?,
    ) {
        if (!state.signedIn || state.subLinkMode || accountId == null) return
        if (state.center.busyAction != null) return
        val gen = generation.get()
        emitCenter {
            it.copy(busyAction = action, actionMessage = null, actionError = null)
        }
        executor.execute {
            try {
                val message = block()
                if (gen != generation.get()) return@execute
                emitCenter {
                    it.copy(busyAction = null, actionMessage = message)
                }
            } catch (e: AccountException) {
                if (gen != generation.get()) return@execute
                if (e.kind == AccountErrorKind.SESSION_EXPIRED) {
                    expireSession()
                } else {
                    emitCenter {
                        it.copy(busyAction = null, actionError = e.message)
                    }
                }
            } catch (e: CenterApiException) {
                if (gen != generation.get()) return@execute
                emitCenter {
                    it.copy(busyAction = null, actionError = e.message)
                }
            } catch (_: Exception) {
                if (gen != generation.get()) return@execute
                emitCenter {
                    it.copy(
                        busyAction = null,
                        actionError = "操作失败，请稍后重试。",
                    )
                }
            }
        }
    }

    /** Quote first; confirm is a separate explicit tap. */
    fun quoteOffer(offerRef: String) {
        centerWrite("quote") {
            val quote = withIntent(
                scope = "checkout-quote:$offerRef",
                fingerprint = fingerprintOf(offerRef),
            ) { key ->
                withFreshAccess { token ->
                    requireCenterApi().checkoutQuote(token, offerRef, key)
                }
            }
            emitCenter { it.copy(quote = quote) }
            if (quote.available) {
                null
            } else {
                "余额不足，还差 ${quote.shortfallUnits} Coins，请先充值。"
            }
        }
    }

    fun dismissQuote() {
        emitCenter { it.copy(quote = null) }
    }

    fun confirmQuote() {
        val quote = state.center.quote ?: return
        if (!quote.available) return
        centerWrite("confirm") {
            try {
                val order = withIntent(
                    scope = "checkout-confirm:${quote.quoteRef}",
                    fingerprint = fingerprintOf(quote.quoteRef),
                ) { key ->
                    withFreshAccess { token ->
                        requireCenterApi().checkoutConfirm(token, quote.quoteRef, key)
                    }
                }
                emitCenter { it.copy(quote = null) }
                val gen = generation.get()
                loadCenterLocked(gen)
                syncLocked(gen)
                "购买成功，订单 ${order.orderRef} 已确认，套餐与节点已同步。"
            } catch (e: CenterApiException) {
                if (e.code == "quote_expired" || e.code == "quote_stale") {
                    // Definitive: intent already cleared. Re-quote so
                    // the user confirms the fresh price explicitly.
                    val fresh = withIntent(
                        scope = "checkout-quote:${quote.offer.offerRef}",
                        fingerprint = fingerprintOf(quote.offer.offerRef),
                    ) { key ->
                        withFreshAccess { token ->
                            requireCenterApi().checkoutQuote(
                                token, quote.offer.offerRef, key,
                            )
                        }
                    }
                    emitCenter { it.copy(quote = fresh) }
                    throw CenterApiException(
                        e.code, e.httpStatus,
                        centerErrorMessage(e.code), definitive = true,
                    )
                }
                throw e
            }
        }
    }

    fun cancelCenterOrder(orderRef: String) {
        centerWrite("cancel-order") {
            withIntent(
                scope = "checkout-cancel:$orderRef",
                fingerprint = fingerprintOf(orderRef),
            ) { key ->
                withFreshAccess { token ->
                    requireCenterApi().checkoutCancel(token, orderRef, key)
                }
            }
            loadCenterLocked(generation.get())
            "订单已取消，预留的 Coins 已释放。"
        }
    }

    fun loadMoreCenterOrders() {
        if (state.center.loading.isNotEmpty()) return
        val (afterCreatedAt, afterOrderRef) = commerceCursor
        if (afterCreatedAt == null || afterOrderRef == null) return
        val gen = generation.get()
        emitCenter { it.copy(loading = it.loading + CenterSection.ORDERS) }
        executor.execute {
            loadCenterSection(gen, CenterSection.ORDERS) {
                val page = withFreshAccess { token ->
                    requireCenterApi().commerceOrders(token, afterCreatedAt, afterOrderRef)
                }
                commerceCursor = page.nextCursorCreatedAt to
                    page.nextCursorOrderRef
                emitCenter {
                    it.copy(
                        commerceOrders = it.commerceOrders + page.orders,
                        ordersHasMore = page.nextCursorOrderRef != null,
                    )
                }
            }
        }
    }

    fun createRecharge(offerRef: String, paymentMethod: String) {
        if (paymentMethod != "alipay" && paymentMethod != "wechat_pay") return
        centerWrite("recharge") {
            val order = withIntent(
                scope = "recharge-create:$offerRef:$paymentMethod",
                fingerprint = fingerprintOf(offerRef, paymentMethod),
            ) { key ->
                withFreshAccess { token ->
                    requireCenterApi().createRechargeOrder(
                        token, offerRef, paymentMethod, key,
                    )
                }
            }
            emitCenter {
                it.copy(
                    activeRecharge = order,
                    rechargeQrRows = order.payUrl
                        ?.let { url -> qrRows(url) } ?: emptyList(),
                    rechargeOrders = listOf(order) +
                        it.rechargeOrders.filter { o ->
                            o.orderRef != order.orderRef
                        },
                )
            }
            if (!order.terminal) startRechargePolling(order.orderRef)
            when {
                order.credited -> "充值已到账，Coins 已入钱包。"
                order.payUrl == null ->
                    "充值订单已创建，但支付入口暂不可用，请稍后在订单中查看状态，不要重复创建。"
                else -> null
            }
        }
    }

    fun dismissRecharge() {
        stopRechargePolling()
        emitCenter { it.copy(activeRecharge = null, rechargeQrRows = emptyList()) }
    }

    private fun startRechargePolling(orderRef: String) {
        if (pollingOrderRef == orderRef && pollTask != null) return
        stopRechargePolling()
        pollingOrderRef = orderRef
        val gen = generation.get()
        pollTask = pollExecutor.scheduleWithFixedDelay(
            {
                executor.execute { pollRechargeOnce(gen, orderRef) }
            },
            RECHARGE_POLL_MS, RECHARGE_POLL_MS,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    private fun stopRechargePolling() {
        pollTask?.cancel(false)
        pollTask = null
        pollingOrderRef = null
    }

    private fun pollRechargeOnce(gen: Long, orderRef: String) {
        if (gen != generation.get() || accountId == null ||
            state.center.activeRecharge?.orderRef != orderRef
        ) {
            stopRechargePolling()
            return
        }
        val order = try {
            withFreshAccess { token -> requireCenterApi().rechargeOrder(token, orderRef) }
        } catch (e: AccountException) {
            if (e.kind == AccountErrorKind.SESSION_EXPIRED) {
                stopRechargePolling()
                expireSession()
            }
            return // transient: next tick retries
        } catch (_: Exception) {
            return
        }
        if (gen != generation.get()) return
        emitCenter {
            it.copy(
                activeRecharge = order,
                rechargeQrRows = order.payUrl
                    ?.let { url -> qrRows(url) } ?: it.rechargeQrRows,
                rechargeOrders = it.rechargeOrders.map { o ->
                    if (o.orderRef == order.orderRef) order else o
                },
            )
        }
        if (order.terminal) {
            stopRechargePolling()
            val message = when (order.status) {
                "credited" -> "充值已到账，${order.expectedPaidCoinUnits} Coins 已入钱包。"
                "expired" -> "充值订单已过期，未扣款。如需充值请重新创建订单。"
                "failed_no_charge" -> "充值未完成，未扣款，请重新创建订单。"
                else -> "充值结果需要人工核对，请勿重复付款，稍后刷新订单或联系客服。"
            }
            emitCenter { it.copy(actionMessage = message, actionError = null) }
            if (order.credited) loadCenterLocked(gen)
        }
    }

    fun previewGift(code: String) {
        val trimmed = code.trim()
        if (!GIFTCARD_CODE_PATTERN.matches(trimmed)) {
            emitCenter {
                it.copy(actionError = "礼品卡卡密格式不正确，请核对后重试。")
            }
            return
        }
        centerWrite("gift-preview") {
            val preview = requireCenterApi().giftPreview(trimmed)
            emitCenter { it.copy(giftPreview = preview) }
            null
        }
    }

    fun redeemGift(code: String) {
        val trimmed = code.trim()
        if (!GIFTCARD_CODE_PATTERN.matches(trimmed)) {
            emitCenter {
                it.copy(actionError = "礼品卡卡密格式不正确，请核对后重试。")
            }
            return
        }
        centerWrite("gift-redeem") {
            val fp = fingerprintOf(trimmed)
            val redemption = withIntent(
                scope = "gift-redeem:$fp",
                fingerprint = fp,
            ) { key ->
                withFreshAccess { token ->
                    requireCenterApi().giftRedeem(token, trimmed, key)
                }
            }
            emitCenter {
                it.copy(lastRedemption = redemption, giftPreview = null)
            }
            val gen = generation.get()
            loadCenterLocked(gen)
            if (redemption.kind == "subscription") syncLocked(gen)
            if (redemption.credited) {
                "礼品卡兑换成功，已到账。"
            } else {
                "礼品卡已提交，状态：${redemption.status}，请稍后刷新查看。"
            }
        }
    }

    fun purchaseGift(offerRef: String, themeId: String) {
        centerWrite("gift-purchase") {
            val result = withIntent(
                scope = "gift-purchase:$offerRef:$themeId",
                fingerprint = fingerprintOf(offerRef, themeId),
            ) { key ->
                withFreshAccess { token ->
                    requireCenterApi().giftPurchase(token, offerRef, themeId, key)
                }
            }
            emitCenter { it.copy(giftClaim = claimOf(result)) }
            loadCenterLocked(generation.get())
            "礼品卡购买成功。领取链接谁拿到谁可领取，请只发给朋友本人。"
        }
    }

    fun reissueGift(purchaseRef: String) {
        centerWrite("gift-reissue") {
            val result = withIntent(
                scope = "gift-reissue:$purchaseRef",
                fingerprint = fingerprintOf(purchaseRef),
            ) { key ->
                withFreshAccess { token ->
                    requireCenterApi().giftReissue(token, purchaseRef, key)
                }
            }
            emitCenter { it.copy(giftClaim = claimOf(result)) }
            "已生成新的领取链接，旧链接已失效。"
        }
    }

    fun giftEmail(code: String, email: String, message: String) {
        val trimmedCode = code.trim()
        val trimmedEmail = email.trim()
        if (!GIFTCARD_CODE_PATTERN.matches(trimmedCode)) {
            emitCenter {
                it.copy(actionError = "请先购买或补发礼品卡，再用领取码赠送。")
            }
            return
        }
        if (!trimmedEmail.contains('@') || trimmedEmail.length > 254) {
            emitCenter { it.copy(actionError = "邮箱地址不正确，请核对后重试。") }
            return
        }
        centerWrite("gift-email") {
            val fp = fingerprintOf(
                trimmedCode, trimmedEmail.lowercase(), message.trim(),
            )
            withIntent(scope = "gift-email:$fp", fingerprint = fp) { key ->
                withFreshAccess { token ->
                    requireCenterApi().giftEmail(
                        token, trimmedCode, trimmedEmail,
                        message.trim(), key,
                    )
                }
            }
            "领取链接已发送到朋友邮箱。"
        }
    }

    fun clearGiftClaim() {
        emitCenter { it.copy(giftClaim = null) }
    }

    private fun claimOf(result: GiftPurchaseResult): GiftClaim {
        val origin = config.portalWebOrigin
        val link = if (origin != null) {
            "$origin/#portal=redeem&code=${result.code}"
        } else {
            ""
        }
        return GiftClaim(
            purchaseRef = result.purchaseRef,
            code = result.code,
            claimLink = link,
            priceCoins = result.priceCoins,
            claimEndAtEpochMs = result.claimEndAtEpochMs,
            qrRows = qrRows(link.ifBlank { result.code }) ?: emptyList(),
        )
    }

    fun createReferralLink() {
        centerWrite("referral-link") {
            val profile = withIntent(
                scope = "referral-link",
                fingerprint = fingerprintOf("referral-link"),
            ) { key ->
                withFreshAccess { token -> requireCenterApi().referralLink(token, key) }
            }
            emitCenter { it.copy(referralProfile = profile) }
            if (profile.link != null) {
                "邀请链接已生成，可复制发给朋友。"
            } else {
                "邀请链接暂不可用，请稍后再试。"
            }
        }
    }

    fun loadMoreLedger() {
        if (state.center.loading.isNotEmpty()) return
        val (afterOccurredAt, afterEntryRef) = ledgerCursor
        if (afterOccurredAt == null || afterEntryRef == null) return
        val gen = generation.get()
        emitCenter { it.copy(loading = it.loading + CenterSection.WALLET) }
        executor.execute {
            loadCenterSection(gen, CenterSection.WALLET) {
                val page = withFreshAccess { token ->
                    requireCenterApi().walletLedger(token, afterOccurredAt, afterEntryRef)
                }
                ledgerCursor = page.nextCursorOccurredAt to
                    page.nextCursorEntryRef
                emitCenter {
                    it.copy(
                        ledger = it.ledger + page.entries,
                        ledgerHasMore = page.nextCursorEntryRef != null,
                    )
                }
            }
        }
    }

    fun changeCenterPassword(currentPassword: String, newPassword: String) {
        if (currentPassword.isEmpty() || newPassword.length < 8) {
            emitCenter {
                it.copy(actionError = "请填写当前密码，新密码至少 8 位。")
            }
            return
        }
        centerWrite("change-password") {
            withFreshAccess { token ->
                auth.changePassword(token, currentPassword, newPassword)
            }
            "密码已修改。下次登录请使用新密码。"
        }
    }

    fun associateCenterTotp() {
        centerWrite("totp-associate") {
            val secret = withFreshAccess { token -> auth.associateTotp(token) }
            val account = email ?: "FlinkVPN"
            val otpauth = "otpauth://totp/FlinkVPN:$account" +
                "?secret=$secret&issuer=FlinkVPN"
            emitCenter {
                it.copy(
                    security = it.security.copy(
                        totpSecret = secret,
                        totpQrRows = qrRows(otpauth) ?: emptyList(),
                    ),
                )
            }
            "请用验证器 App 扫码或手动输入密钥，再填动态验证码确认开启。"
        }
    }

    fun verifyCenterTotp(code: String) {
        val trimmed = code.trim()
        if (trimmed.length != 6 || !trimmed.all { it.isDigit() }) {
            emitCenter { it.copy(actionError = "请输入 6 位动态验证码。") }
            return
        }
        centerWrite("totp-verify") {
            withFreshAccess { token -> auth.verifyTotp(token, trimmed) }
            emitCenter {
                it.copy(
                    security = it.security.copy(
                        mfaEnabled = true,
                        loaded = true,
                        totpSecret = null,
                        totpQrRows = emptyList(),
                    ),
                )
            }
            "二次验证已开启，下次登录需要动态验证码。"
        }
    }

    fun disableCenterTotp() {
        centerWrite("totp-disable") {
            withFreshAccess { token -> auth.disableTotp(token) }
            emitCenter {
                it.copy(
                    security = it.security.copy(
                        mfaEnabled = false,
                        totpSecret = null,
                        totpQrRows = emptyList(),
                    ),
                )
            }
            "二次验证已关闭。"
        }
    }

    fun cancelCenterTotpSetup() {
        emitCenter {
            it.copy(
                security = it.security.copy(
                    totpSecret = null, totpQrRows = emptyList(),
                ),
            )
        }
    }

    // --- internals -----------------------------------------------------

    private fun acceptTokens(tokens: AuthTokens, userEmail: String, remember: Boolean) {
        accessToken = tokens.accessToken
        accessExpiresAtMs = nowMs() + tokens.expiresInSeconds * 1000
        tokens.refreshToken?.let { refreshToken = it }
        email = userEmail
        rememberMe = remember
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
        loadCenterLocked(gen)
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
                ),
            )
        }.isSuccess
        if (!saved) return false
        return runCatching { store.loadSession() }.getOrNull()
            ?.let { it.accountId == id && it.refreshToken == refresh } == true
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
            emit {
                it.copy(
                    subscription = snapshot,
                    nodes = emptyList(),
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
        val nodes = try {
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
        val tokens = auth.refresh(refresh)
        val userEmail = email ?: ""
        acceptTokens(tokens, userEmail, rememberMe)
        // Rotation: persist the newest refresh token when remembered.
        accountId?.let { persistSessionIfRemembered(it, userEmail, rememberMe) }
    }

    private fun expireSession() {
        stopRechargePolling()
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
            centerApi = HttpAccountCenterApi(config = config),
            store = DpapiSecureSessionStore.create(config.storageNamespace),
            openUrl = openUrl,
            onState = onState,
            config = config,
            configError = configError,
        )

        private const val CENTER_STALE_MS = 60_000L
        private const val RECHARGE_POLL_MS = 3_000L
        private const val INTENT_TTL_MS = 7L * 24 * 60 * 60 * 1000

        /** Subscription placeholder type re-export for UI convenience. */
        val emptySubscription: SubscriptionSnapshot = SubscriptionSnapshot.NONE
    }
}

package com.flylink.desktop.account

import com.flylink.desktop.AccountPhase
import com.flylink.desktop.AccountUiState
import com.flylink.shared.core.account.DesktopBackendConfig
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.PortalConfig
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.SecureSessionStore
import com.flylink.shared.core.account.StoredSession
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.reconcileNodePrefs
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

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
    )

    // Memory-only session material. Never logged, never in UI state.
    private var accessToken: String? = null
    private var accessExpiresAtMs: Long = 0
    private var refreshToken: String? = null
    private var accountId: String? = null
    private var email: String? = null
    private var rememberMe: Boolean = true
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

    /** Launch: restore a remembered session, if one is stored. */
    fun restore() {
        if (configError != null) {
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
        emit {
            it.copy(
                phase = AccountPhase.SIGNING_IN,
                email = null,
                subscription = null,
                nodes = emptyList(),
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
        generation.incrementAndGet()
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
        if (accountId == null) return
        val gen = generation.get()
        executor.execute { syncLocked(gen) }
    }

    fun selectNode(nodeId: String) {
        val node = state.nodes.firstOrNull { it.id == nodeId } ?: return
        if (!node.selectable) return
        val prefs = (state.nodePrefs ?: return).withSelection(node)
        runCatching { store.saveNodePrefs(prefs) }
        emit { it.copy(nodePrefs = prefs, notice = null) }
    }

    fun toggleFavorite(nodeId: String) {
        val prefs = (state.nodePrefs ?: return).withFavoriteToggled(nodeId)
        runCatching { store.saveNodePrefs(prefs) }
        emit { it.copy(nodePrefs = prefs) }
    }

    fun openPortal(destination: PortalDestination) {
        // Isolated mode without an isolated Portal origin: block
        // instead of leaking a commercial/account flow to production.
        val origin = config.portalWebOrigin
        if (origin == null) {
            emit {
                it.copy(
                    error = "隔离模式未配置隔离 Portal，已阻止打开生产 Portal。" +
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
        val prefs = runCatching { store.loadNodePrefs() }.getOrNull()
            ?.takeIf { it.accountId == id }
            ?: NodePrefs(accountId = id)
        emit {
            it.copy(
                phase = AccountPhase.SIGNED_IN,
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
                            "当前账号暂无套餐，可到 Portal 购买后手动同步。"
                        com.flylink.shared.core.account.PlanState.UNKNOWN ->
                            "套餐状态暂时无法确认，请稍后手动同步；" +
                                "确认前请勿重复购买。"
                        else ->
                            "套餐${snapshot.stateLabel()}，节点已不可用。" +
                                "可到 Portal 处理后手动同步。"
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
                            "可稍后手动同步或到 Portal 查看。"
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

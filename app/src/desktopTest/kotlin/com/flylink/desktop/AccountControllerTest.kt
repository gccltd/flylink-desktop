package com.flylink.desktop

import com.flylink.desktop.account.AccountController
import com.flylink.desktop.account.AccountErrorKind
import com.flylink.desktop.account.AccountException
import com.flylink.desktop.account.AuthGateway
import com.flylink.desktop.account.AuthOutcome
import com.flylink.desktop.account.AuthTokens
import com.flylink.desktop.account.DpapiSecureSessionStore
import com.flylink.desktop.account.PortalApi
import com.flylink.shared.core.account.BackendConfigResult
import com.flylink.shared.core.account.MemorySecureSessionStore
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.parseBackendConfig
import com.flylink.shared.core.account.NodeEndpoint
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.SubscriptionNodes
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.SecureSessionStore
import com.flylink.shared.core.account.StoredSession
import com.flylink.shared.core.account.SubscriptionSnapshot
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeAuth(
    var loginOutcome: AuthOutcome = AuthOutcome.Authenticated(
        AuthTokens("access-1", "refresh-1", 3600),
    ),
    var refreshTokens: AuthTokens = AuthTokens("access-2", "refresh-2", 3600),
    var refreshFailure: AccountException? = null,
) : AuthGateway {
    var loginPassword: String? = null
    var refreshCalls = 0
    override fun login(email: String, password: String): AuthOutcome {
        loginPassword = password
        return loginOutcome
    }

    override fun totp(
        cognitoSession: String,
        username: String,
        code: String,
    ): AuthTokens {
        if (code != "123456") {
            throw AccountException(
                AccountErrorKind.TOTP_FAILED, "动态验证码不正确，请核对后重试。",
            )
        }
        return AuthTokens("access-totp", "refresh-totp", 3600)
    }

    override fun refresh(refreshToken: String): AuthTokens {
        refreshCalls++
        refreshFailure?.let { throw it }
        return refreshTokens
    }
}

private class FakeApi(
    var account: String = "acc-1",
    var snapshot: SubscriptionSnapshot = SubscriptionSnapshot(
        planId = "monthly_basic", planLabel = "基础月付",
        state = PlanState.ACTIVE, totalBytes = 1000, unlimited = false,
        usedBytes = 100, remainingBytes = 900,
        validFromEpochMs = 0, validUntilEpochMs = Long.MAX_VALUE / 2,
        usageUpdatedAtEpochMs = 0, maxDevices = 3,
    ),
    var nodeList: List<NodeItem> = listOf(
        NodeItem("n1", "日本 01", "vless", supported = true, info = false),
        NodeItem("n2", "新加坡 01", "ss", supported = true, info = false),
    ),
    var nodeEndpoints: Map<String, NodeEndpoint> = emptyMap(),
    var fail401Once: Boolean = false,
    var nodesFailure: AccountException? = null,
) : PortalApi {
    var lastAccountToken: String? = null
    var lastSubscriptionToken: String? = null
    override fun accountId(accessToken: String): String {
        lastAccountToken = accessToken
        return account
    }
    override fun subscription(
        accessToken: String,
        nowEpochMs: Long,
    ): SubscriptionSnapshot {
        lastSubscriptionToken = accessToken
        if (fail401Once) {
            fail401Once = false
            throw AccountException.sessionExpired()
        }
        return snapshot
    }

    override fun nodes(
        accessToken: String,
        nowEpochMs: Long,
        fallbackPlanId: String?,
    ): SubscriptionNodes {
        nodesFailure?.let { throw it }
        return SubscriptionNodes(nodeList, nodeEndpoints)
    }
}

/** Store whose clear/save can throw or silently do nothing. */
private class FaultyStore(
    val inner: MemorySecureSessionStore = MemorySecureSessionStore(),
    var clearThrows: Boolean = false,
    var clearQuietlyFails: Boolean = false,
    var saveThrows: Boolean = false,
    var saveQuietlyFails: Boolean = false,
) : SecureSessionStore by inner {
    override fun saveSession(session: StoredSession) {
        if (saveThrows) throw IllegalStateException("save failed")
        if (!saveQuietlyFails) inner.saveSession(session)
    }

    override fun clearSession() {
        if (clearThrows) throw IllegalStateException("clear failed")
        if (!clearQuietlyFails) inner.clearSession()
    }

    override fun clearNodePrefs() {
        if (clearThrows) throw IllegalStateException("clear failed")
        if (!clearQuietlyFails) inner.clearNodePrefs()
    }

    override fun clearAll() {
        clearSession()
        clearNodePrefs()
    }
}

private fun snapshotInState(state: PlanState): SubscriptionSnapshot =
    SubscriptionSnapshot(
        planId = "monthly_basic", planLabel = "基础月付",
        state = state, totalBytes = 1000, unlimited = false,
        usedBytes = 100, remainingBytes = 900,
        validFromEpochMs = 0, validUntilEpochMs = Long.MAX_VALUE / 2,
        usageUpdatedAtEpochMs = 0, maxDevices = 3,
    )

class AccountControllerTest {
    private fun controller(
        auth: FakeAuth = FakeAuth(),
        api: FakeApi = FakeApi(),
        store: SecureSessionStore = MemorySecureSessionStore(),
        latencyProbe: (NodeEndpoint) -> NodeLatency = { NodeLatency.Ok(42) },
    ): Pair<AccountController, () -> AccountUiState> {
        val latch = CountDownLatch(1)
        var latest = AccountUiState()
        val controller = AccountController(
            auth = auth,
            api = api,
            store = store,
            openUrl = {},
            nowMs = { 1_700_000_000_000L },
            latencyProbe = latencyProbe,
            onState = {
                latest = it
                if (!it.busy && it.phase != AccountPhase.RESTORING) {
                    latch.countDown()
                }
            },
        )
        return controller to {
            latch.await(5, TimeUnit.SECONDS)
            // Give the single-thread executor a beat to finish sync.
            Thread.sleep(50)
            latest
        }
    }

    @Test
    fun loginSyncsRealDataAndPersistsOnlyRefreshToken() {
        val store = MemorySecureSessionStore()
        val (controller, awaitState) = controller(store = store)
        controller.login("yi@example.com", "pw-not-stored", remember = true)
        val state = awaitState()
        assertEquals(AccountPhase.SIGNED_IN, state.phase)
        assertEquals("基础月付", state.subscription?.planLabel)
        assertEquals(2, state.nodes.size)
        assertEquals("n1", state.nodePrefs?.selectedNodeId)
        val stored = store.loadSession()!!
        assertEquals("refresh-1", stored.refreshToken)
        assertFalse(stored.encode().contains("pw-not-stored"))
    }

    @Test
    fun rememberOffPersistsNothing() {
        val store = MemorySecureSessionStore()
        val (controller, awaitState) = controller(store = store)
        controller.login("yi@example.com", "pw", remember = false)
        assertEquals(AccountPhase.SIGNED_IN, awaitState().phase)
        assertNull(store.loadSession())
    }

    @Test
    fun totpFlowAndWrongCode() {
        val auth = FakeAuth(
            loginOutcome = AuthOutcome.TotpRequired("sess", "yi@example.com"),
        )
        val (controller, awaitState) = controller(auth = auth)
        controller.login("yi@example.com", "pw", remember = true)
        assertEquals(AccountPhase.TOTP_REQUIRED, awaitState().phase)
        controller.submitTotp("000000")
        Thread.sleep(100)
        assertEquals(
            AccountPhase.TOTP_REQUIRED,
            controller.currentState().phase,
        )
        controller.submitTotp("123456")
        Thread.sleep(150)
        assertEquals(AccountPhase.SIGNED_IN, controller.currentState().phase)
    }

    @Test
    fun logoutClearsStoreAndCaches() {
        val store = MemorySecureSessionStore()
        val (controller, awaitState) = controller(store = store)
        controller.login("yi@example.com", "pw", remember = true)
        awaitState()
        controller.selectNode("n2")
        controller.toggleFavorite("n2")
        assertEquals("n2", store.loadNodePrefs()?.selectedNodeId)
        controller.logout()
        val state = controller.currentState()
        assertEquals(AccountPhase.SIGNED_OUT, state.phase)
        assertTrue(state.nodes.isEmpty())
        assertNull(state.subscription)
        assertNull(store.loadSession())
        assertNull(store.loadNodePrefs())
    }

    @Test
    fun restoreExpiredSessionClearsAndSaysSo() {
        val store = MemorySecureSessionStore()
        store.saveSession(
            StoredSession(
                email = "yi@example.com", accountId = "acc-1",
                refreshToken = "dead-refresh",
                savedAtEpochMs = 1_700_000_000_000L, rememberMe = true,
            ),
        )
        val auth = FakeAuth(
            refreshFailure = AccountException.sessionExpired(),
        )
        val (controller, awaitState) = controller(auth = auth, store = store)
        controller.restore()
        val state = awaitState()
        assertEquals(AccountPhase.SIGNED_OUT, state.phase)
        assertTrue(state.notice!!.contains("登录已过期"))
        assertNull(store.loadSession())
    }

    @Test
    fun restoreNetworkFailureKeepsStoredSession() {
        val store = MemorySecureSessionStore()
        store.saveSession(
            StoredSession(
                email = "yi@example.com", accountId = "acc-1",
                refreshToken = "refresh-keep",
                savedAtEpochMs = 1_700_000_000_000L, rememberMe = true,
            ),
        )
        val auth = FakeAuth(refreshFailure = AccountException.network())
        val (controller, awaitState) = controller(auth = auth, store = store)
        controller.restore()
        val state = awaitState()
        assertEquals(AccountPhase.SIGNED_OUT, state.phase)
        assertEquals("refresh-keep", store.loadSession()?.refreshToken)
    }

    @Test
    fun sync401RefreshesOnceAndRetries() {
        val auth = FakeAuth()
        val api = FakeApi(fail401Once = true)
        val (controller, awaitState) = controller(auth = auth, api = api)
        controller.login("yi@example.com", "pw", remember = true)
        val state = awaitState()
        assertEquals(AccountPhase.SIGNED_IN, state.phase)
        assertEquals(1, auth.refreshCalls)
        assertEquals("基础月付", state.subscription?.planLabel)
    }

    @Test
    fun accountSwitchClearsPreviousNodePrefs() {
        val store = MemorySecureSessionStore()
        store.saveSession(
            StoredSession(
                email = "old@example.com", accountId = "acc-old",
                refreshToken = "refresh-old",
                savedAtEpochMs = 1_700_000_000_000L, rememberMe = true,
            ),
        )
        store.saveNodePrefs(
            NodePrefs(
                accountId = "acc-old",
                selectedNodeId = "n2",
                favoriteIds = listOf("n2"),
            ),
        )
        val api = FakeApi(account = "acc-new")
        val (controller, awaitState) = controller(api = api, store = store)
        controller.login("new@example.com", "pw", remember = true)
        val state = awaitState()
        assertEquals("acc-new", state.nodePrefs?.accountId)
        assertTrue(state.nodePrefs!!.favoriteIds.isEmpty())
        assertEquals("acc-new", store.loadSession()?.accountId)
    }

    @Test
    fun noPlanShowsHonestEmptyNodes() {
        val api = FakeApi(
            snapshot = SubscriptionSnapshot.NONE,
            nodeList = listOf(
                NodeItem("x", "不该出现", "vless", true, false),
            ),
        )
        val (controller, awaitState) = controller(api = api)
        controller.login("yi@example.com", "pw", remember = true)
        val state = awaitState()
        assertEquals(PlanState.NONE, state.subscription?.state)
        assertTrue(state.nodes.isEmpty())
        assertTrue(state.notice!!.contains("暂无套餐"))
    }

    // --- External acceptance 2026-12-19: 11 supplemental failures ---

    private fun awaitSync(controller: AccountController) {
        val deadline = System.currentTimeMillis() + 5_000
        while (controller.currentState().syncing &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        Thread.sleep(50)
    }

    @Test
    fun logoutStorageException() {
        val store = FaultyStore()
        val (controller, awaitState) = controller(store = store)
        controller.login("yi@example.com", "pw", remember = true)
        awaitState()
        store.clearThrows = true
        controller.logout()
        val state = controller.currentState()
        assertEquals(AccountPhase.SIGNED_OUT, state.phase)
        // Must not claim the local session was cleared.
        assertTrue(state.error!!.contains("未能清除"))
        assertFalse((state.notice ?: "").contains("已清除"))
    }

    @Test
    fun logoutQuietDeleteFailure() {
        val store = FaultyStore()
        val (controller, awaitState) = controller(store = store)
        controller.login("yi@example.com", "pw", remember = true)
        awaitState()
        store.clearQuietlyFails = true
        controller.logout()
        val state = controller.currentState()
        assertTrue(state.error!!.contains("未能清除"))
        assertFalse((state.notice ?: "").contains("已清除"))
    }

    private fun staleAfterPlanChange(newState: PlanState) {
        val api = FakeApi()
        val (controller, awaitState) = controller(api = api)
        controller.login("yi@example.com", "pw", remember = true)
        assertEquals(PlanState.ACTIVE, awaitState().subscription?.state)
        api.snapshot = snapshotInState(newState)
        api.nodesFailure = AccountException.network()
        controller.sync()
        awaitSync(controller)
        val state = controller.currentState()
        assertEquals(newState, state.subscription?.state)
        assertTrue(state.nodes.isEmpty())
        assertFalse((state.notice ?: "").contains("切换到可用节点"))
    }

    @Test
    fun staleAfterExpiry() = staleAfterPlanChange(PlanState.EXPIRED)

    @Test
    fun staleAfterQuotaExhaustion() =
        staleAfterPlanChange(PlanState.EXHAUSTED)

    @Test
    fun staleAfterDisable() = staleAfterPlanChange(PlanState.DISABLED)

    @Test
    fun firstSyncRetainsExpiredPlanWhenNodesFail() {
        val api = FakeApi(
            snapshot = snapshotInState(PlanState.EXPIRED),
            nodesFailure = AccountException.network(),
        )
        val (controller, awaitState) = controller(api = api)
        controller.login("yi@example.com", "pw", remember = true)
        val state = awaitState()
        assertEquals(PlanState.EXPIRED, state.subscription?.state)
        assertTrue(state.nodes.isEmpty())
    }

    @Test
    fun noSwitchClaimAfterNoNodes() {
        val api = FakeApi()
        val (controller, awaitState) = controller(api = api)
        controller.login("yi@example.com", "pw", remember = true)
        awaitState()
        api.nodeList = emptyList()
        controller.sync()
        awaitSync(controller)
        val state = controller.currentState()
        assertTrue(state.nodes.isEmpty())
        assertFalse((state.notice ?: "").contains("切换到可用节点"))
        assertTrue((state.notice ?: "").contains("没有可用节点"))
    }

    @Test
    fun noSwitchClaimAfterLossOfPlan() {
        val api = FakeApi()
        val (controller, awaitState) = controller(api = api)
        controller.login("yi@example.com", "pw", remember = true)
        awaitState()
        api.snapshot = SubscriptionSnapshot.NONE
        controller.sync()
        awaitSync(controller)
        val state = controller.currentState()
        assertEquals(PlanState.NONE, state.subscription?.state)
        assertTrue(state.nodes.isEmpty())
        assertFalse((state.notice ?: "").contains("切换到可用节点"))
    }

    @Test
    fun failedSaveMustBeVisible() {
        for (quiet in listOf(false, true)) {
            val store = FaultyStore(
                saveThrows = !quiet,
                saveQuietlyFails = quiet,
            )
            val (controller, awaitState) = controller(store = store)
            controller.login("yi@example.com", "pw", remember = true)
            val state = awaitState()
            assertEquals(AccountPhase.SIGNED_IN, state.phase)
            val visible = (state.error ?: "") + (state.notice ?: "")
            assertTrue(
                visible.contains("记住登录") && visible.contains("失败"),
                "quiet=$quiet visible=$visible",
            )
        }
    }
}

class DpapiSecureStoreTest {
    /**
     * Real DPAPI round-trip. Only runs on Windows (CI windows runner /
     * Yi PC); elsewhere it returns early — a skip is not evidence, and
     * the PR body says so. The file-content assertion proves no
     * plaintext token touches disk.
     */
    @Test
    fun dpapiRoundTripOnWindows() {
        if (!DpapiSecureSessionStore.isWindows()) return
        val dir = Files.createTempDirectory("flylink-dpapi-test").toFile()
        try {
            val store = DpapiSecureSessionStore(dir)
            val session = StoredSession(
                email = "yi@example.com", accountId = "acc-1",
                refreshToken = "refresh-secret-value",
                savedAtEpochMs = 42L, rememberMe = true,
            )
            store.saveSession(session)
            val onDisk = File(dir, "session.dpapi").readBytes()
            assertFalse(
                String(onDisk, Charsets.UTF_8).contains("refresh-secret-value"),
            )
            val loaded = DpapiSecureSessionStore(dir).loadSession()!!
            assertEquals("refresh-secret-value", loaded.refreshToken)
            store.saveNodePrefs(NodePrefs(accountId = "acc-1"))
            assertEquals(
                "acc-1",
                DpapiSecureSessionStore(dir).loadNodePrefs()?.accountId,
            )
            store.clearAll()
            assertNull(store.loadSession())
            assertNull(store.loadNodePrefs())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun isolatedModeBannerAndPortalBlock() {
        val config = (parseBackendConfig(
            mapOf(
                "FLYLINK_ISOLATED_BACKEND" to "1",
                "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:8787",
            ),
        ) as BackendConfigResult.Ok).config
        var opened: String? = null
        val controller = AccountController(
            auth = FakeAuth(),
            api = FakeApi(),
            store = MemorySecureSessionStore(),
            openUrl = { opened = it },
            onState = {},
            config = config,
        )
        assertTrue(
            controller.currentState().backendBanner!!.contains("隔离模式"),
        )
        // No isolated Portal origin: blocked, never production.
        controller.openPortal(PortalDestination.RECHARGE)
        assertNull(opened)
        assertTrue(
            controller.currentState().error!!.contains("已阻止打开生产用户中心"),
        )
    }

    private fun isolatedConfig() = (parseBackendConfig(
        mapOf(
            "FLYLINK_ISOLATED_BACKEND" to "1",
            "FLYLINK_ISOLATED_API_ORIGIN" to "http://127.0.0.1:18787",
        ),
    ) as BackendConfigResult.Ok).config

    private fun awaitSignedIn(
        controller: AccountController,
    ): AccountUiState {
        repeat(100) {
            val state = controller.currentState()
            if (state.phase == AccountPhase.SIGNED_IN && !state.syncing) {
                return state
            }
            Thread.sleep(50)
        }
        return controller.currentState()
    }

    @Test
    fun isolatedLoginUsesIsoTokenAndRemembersNothing() {
        // Iso-login outcome: access token only, no refresh token.
        val auth = FakeAuth(
            loginOutcome = AuthOutcome.Authenticated(
                AuthTokens("iso-token-1", null, 3600),
            ),
        )
        val api = FakeApi(account = "acct-iso-1")
        val store = MemorySecureSessionStore()
        val controller = AccountController(
            auth = auth,
            api = api,
            store = store,
            openUrl = {},
            nowMs = { 1_700_000_000_000L },
            onState = {},
            config = isolatedConfig(),
        )
        assertTrue(controller.currentState().isolatedMode)
        // Username (not an email) + remember checked: the iso
        // session must still not be persisted.
        controller.login("iso-tester", "pw", remember = true)
        val state = awaitSignedIn(controller)
        assertEquals(AccountPhase.SIGNED_IN, state.phase)
        assertEquals("iso-tester", state.email)
        assertEquals(2, state.nodes.size)
        // The iso token is what entitlements/account calls carry;
        // Grant registration/issuance reads the same accessor.
        assertEquals("iso-token-1", api.lastAccountToken)
        assertEquals("iso-token-1", api.lastSubscriptionToken)
        assertEquals(
            "iso-token-1", controller.accessTokenForDesktopGrant(),
        )
        assertNull(store.loadSession())
        assertFalse(
            state.notice?.contains("记住登录保存失败") ?: false,
        )
        assertEquals(0, auth.refreshCalls)
    }

    @Test
    fun isolatedRestoreNeverResurrectsASession() {
        val auth = FakeAuth()
        val store = MemorySecureSessionStore()
        // A session an older build may have left in the isolated
        // namespace must be dropped, never refreshed/restored.
        store.saveSession(
            StoredSession(
                email = "iso-tester", accountId = "acct-iso-1",
                refreshToken = "stale-refresh",
                savedAtEpochMs = 1_700_000_000_000L, rememberMe = true,
            ),
        )
        val controller = AccountController(
            auth = auth,
            api = FakeApi(),
            store = store,
            openUrl = {},
            nowMs = { 1_700_000_000_000L },
            onState = {},
            config = isolatedConfig(),
        )
        controller.restore()
        val state = controller.currentState()
        assertEquals(AccountPhase.SIGNED_OUT, state.phase)
        assertNull(state.rememberedEmail)
        assertNull(store.loadSession())
        assertEquals(0, auth.refreshCalls)
    }

    @Test
    fun misconfiguredIsolationBlocksLogin() {
        val auth = FakeAuth()
        val controller = AccountController(
            auth = auth,
            api = FakeApi(),
            store = MemorySecureSessionStore(),
            openUrl = {},
            onState = {},
            configError = "隔离配置无效，已阻止登录与连接，不会回退到生产后端。",
        )
        controller.login("yi@example.com", "pw", remember = true)
        controller.restore()
        val state = controller.currentState()
        assertEquals(AccountPhase.SIGNED_OUT, state.phase)
        assertTrue(state.error!!.contains("不会回退到生产"))
        assertTrue(state.backendBanner!!.contains("不会回退到生产"))
        // The auth gateway was never touched.
        assertNull(auth.loginPassword)
    }

    @Test
    fun corruptBlobFailsClosed() {
        val dir = Files.createTempDirectory("flylink-dpapi-corrupt").toFile()
        try {
            File(dir, "session.dpapi").writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = DpapiSecureSessionStore(
                dir,
                protect = { it },
                unprotect = { throw IllegalStateException("bad blob") },
            )
            assertNull(store.loadSession())
            assertFalse(File(dir, "session.dpapi").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun latencyTestFillsMeasuredResultsAndSkipsNoEndpoint() {
        val api = FakeApi(
            nodeEndpoints = mapOf(
                "n1" to NodeEndpoint("vless", "jp.example.com", 443),
            ),
        )
        val (controller, awaitState) = controller(
            api = api,
            latencyProbe = { NodeLatency.Ok(123) },
        )
        controller.login("yi@example.com", "pw", remember = true)
        assertEquals(AccountPhase.SIGNED_IN, awaitState().phase)
        controller.testNodeLatency()
        val deadline = System.currentTimeMillis() + 5_000
        while (controller.currentState().latencyTesting &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        val state = controller.currentState()
        assertFalse(state.latencyTesting)
        assertEquals<NodeLatency>(NodeLatency.Ok(123), state.nodeLatency["n1"])
        // n2 has no probe endpoint: stays untested, never invented.
        assertTrue(state.nodeLatency["n2"] == null)
    }
}

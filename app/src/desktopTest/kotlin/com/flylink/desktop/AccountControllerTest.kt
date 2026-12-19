package com.flylink.desktop

import com.flylink.desktop.account.AccountController
import com.flylink.desktop.account.AccountErrorKind
import com.flylink.desktop.account.AccountException
import com.flylink.desktop.account.AuthGateway
import com.flylink.desktop.account.AuthOutcome
import com.flylink.desktop.account.AuthTokens
import com.flylink.desktop.account.DpapiSecureSessionStore
import com.flylink.desktop.account.PortalApi
import com.flylink.shared.core.account.MemorySecureSessionStore
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.PlanState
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
    var fail401Once: Boolean = false,
) : PortalApi {
    override fun accountId(accessToken: String): String = account
    override fun subscription(
        accessToken: String,
        nowEpochMs: Long,
    ): SubscriptionSnapshot {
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
    ): List<NodeItem> = nodeList
}

class AccountControllerTest {
    private fun controller(
        auth: FakeAuth = FakeAuth(),
        api: FakeApi = FakeApi(),
        store: MemorySecureSessionStore = MemorySecureSessionStore(),
    ): Pair<AccountController, () -> AccountUiState> {
        val latch = CountDownLatch(1)
        var latest = AccountUiState()
        val controller = AccountController(
            auth = auth,
            api = api,
            store = store,
            openUrl = {},
            nowMs = { 1_700_000_000_000L },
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
}

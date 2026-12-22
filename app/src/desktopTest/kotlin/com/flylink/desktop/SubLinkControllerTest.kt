package com.flylink.desktop

import com.flylink.desktop.account.AccountController
import com.flylink.desktop.account.AuthGateway
import com.flylink.desktop.account.AuthOutcome
import com.flylink.desktop.account.AuthTokens
import com.flylink.desktop.account.PortalApi
import com.flylink.desktop.account.SubLinkErrorKind
import com.flylink.desktop.account.SubLinkException
import com.flylink.desktop.account.SubLinkFetcher
import com.flylink.desktop.account.validateSubLinkUrl
import com.flylink.shared.core.account.MemorySecureSessionStore
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.SubscriptionNodes
import com.flylink.shared.core.account.StoredSession
import com.flylink.shared.core.account.StoredSubLink
import com.flylink.shared.core.account.SubscriptionSnapshot
import com.flylink.shared.core.account.PlanState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeFetcher(
    var artifact: String = ARTIFACT,
    var failure: SubLinkException? = null,
) : SubLinkFetcher {
    var lastUrl: String? = null
    override fun fetch(url: String): String {
        lastUrl = url
        failure?.let { throw it }
        return artifact
    }

    companion object {
        const val ARTIFACT =
            "trojan://pw123@203.0.113.9:443?sni=tj.example.com#香港%20Trojan\n" +
                "ss://YWVzLTI1Ni1nY206c2VjcmV0LXB3@198.51.100.7:8388#日本%20SS"
    }
}

private class StubAuth : AuthGateway {
    override fun login(email: String, password: String): AuthOutcome =
        AuthOutcome.Authenticated(AuthTokens("access", "refresh", 3600))

    override fun totp(
        cognitoSession: String,
        username: String,
        code: String,
    ): AuthTokens = AuthTokens("access", "refresh", 3600)

    override fun refresh(refreshToken: String): AuthTokens =
        AuthTokens("access-2", "refresh-2", 3600)
}

private class StubApi : PortalApi {
    override fun accountId(accessToken: String): String = "acc-1"
    override fun subscription(
        accessToken: String,
        nowEpochMs: Long,
    ): SubscriptionSnapshot = SubscriptionSnapshot(
        planId = "monthly_basic", planLabel = "基础月付",
        state = PlanState.ACTIVE, totalBytes = 1000, unlimited = false,
        usedBytes = 100, remainingBytes = 900,
        validFromEpochMs = 0, validUntilEpochMs = Long.MAX_VALUE / 2,
        usageUpdatedAtEpochMs = 0, maxDevices = 3,
    )

    override fun nodes(
        accessToken: String,
        nowEpochMs: Long,
        fallbackPlanId: String?,
    ): SubscriptionNodes = SubscriptionNodes(
        listOf(
            NodeItem("n1", "账号节点", "vless", supported = true, info = false),
        ),
        emptyMap(),
    )
}

class SubLinkControllerTest {
    private fun controller(
        store: MemorySecureSessionStore = MemorySecureSessionStore(),
        fetcher: FakeFetcher = FakeFetcher(),
    ): Pair<AccountController, () -> AccountUiState> {
        var latest = AccountUiState()
        val controller = AccountController(
            auth = StubAuth(),
            api = StubApi(),
            store = store,
            openUrl = {},
            nowMs = { 1_700_000_000_000L },
            onState = { latest = it },
            subLinkFetcher = fetcher,
        )
        return controller to { latest }
    }

    private fun await(state: () -> AccountUiState, cond: (AccountUiState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (cond(state())) return
            Thread.sleep(20)
        }
        error("timed out waiting for state: ${state()}")
    }

    @Test
    fun importSyncsNodesSavesLinkAndSelectsUsable() {
        val store = MemorySecureSessionStore()
        val (controller, state) = controller(store = store)
        controller.importSubLink("https://sub.example.com/link?token=abc")
        await(state) { it.subLinkMode && it.nodes.size == 2 && !it.subLinkImporting }
        assertTrue(state().nodes.all { it.localConnectable && it.usable })
        assertNull(state().email)
        assertNotNull(state().lastSyncLabel)
        val saved = assertNotNull(store.loadSubLink())
        assertTrue(saved.active)
        assertFalse(saved.toString().contains("token=abc"))
        assertTrue(state().hasSubLink)
        // First usable node is auto-selected; local intent builds a
        // projection pinned to the node's public IP.
        val intent = assertNotNull(controller.localConnectIntent())
        val projText = intent.projection.decodeToString()
        assertTrue(
            projText.contains("203.0.113.9") || projText.contains("198.51.100.7"),
            "projection must pin the selected node's endpoint",
        )
        assertFalse(intent.toString().contains("pw123"))
    }

    @Test
    fun failedImportKeepsOldLinkAndAllUnsupportedDoesNotSave() {
        val store = MemorySecureSessionStore()
        store.saveSubLink(
            StoredSubLink("https://old.example.com/x", 1L, active = false),
        )
        val fetcher = FakeFetcher(
            failure = SubLinkException(SubLinkErrorKind.LINK_EXPIRED),
        )
        val (controller, state) = controller(store = store, fetcher = fetcher)
        controller.importSubLink("https://new.example.com/y")
        await(state) { it.error != null && !it.subLinkImporting }
        assertEquals("https://old.example.com/x", store.loadSubLink()?.url)
        assertFalse(state().subLinkMode)

        val store2 = MemorySecureSessionStore()
        val (c2, s2) = controller(
            store = store2,
            fetcher = FakeFetcher(artifact = "socks5://u:p@sk.example.com:1080#S"),
        )
        c2.importSubLink("https://sub.example.com/z")
        await(s2) { it.error != null && !it.subLinkImporting }
        assertNull(store2.loadSubLink())
        assertTrue(s2().error!!.contains("不支持"))
    }

    @Test
    fun clearSubLinkKeepsAccountSessionAndLogoutKeepsLink() {
        val store = MemorySecureSessionStore()
        store.saveSession(
            StoredSession("yi@example.com", "acc-1", "refresh", 1L, rememberMe = true),
        )
        val (controller, state) = controller(store = store)
        controller.importSubLink("https://sub.example.com/link")
        await(state) { it.subLinkMode }
        controller.logout() // subscription mode: clears the link only
        await(state) { !it.hasSubLink && it.phase == AccountPhase.SIGNED_OUT }
        assertNull(store.loadSubLink())
        assertNotNull(store.loadSession())

        // Account logout keeps a saved (inactive) link.
        store.saveSubLink(
            StoredSubLink("https://sub.example.com/link", 1L, active = false),
        )
        controller.login("yi@example.com", "pw", remember = true)
        await(state) { it.signedIn && !it.subLinkMode }
        assertNotNull(store.loadSubLink())
        assertFalse(store.loadSubLink()!!.active)
        controller.logout()
        await(state) { it.phase == AccountPhase.SIGNED_OUT }
        assertNotNull(store.loadSubLink())
        assertTrue(state().hasSubLink)
    }

    @Test
    fun activeLinkRestoresAndSyncsOnStart() {
        val store = MemorySecureSessionStore()
        store.saveSubLink(
            StoredSubLink("https://sub.example.com/link", 1L, active = true),
        )
        store.saveSession(
            StoredSession("yi@example.com", "acc-1", "refresh", 1L, rememberMe = true),
        )
        val (controller, state) = controller(store = store)
        controller.restore()
        await(state) { it.subLinkMode && it.nodes.size == 2 }
    }

    @Test
    fun manualSyncFailureKeepsNodes() {
        val fetcher = FakeFetcher()
        val (controller, state) = controller(fetcher = fetcher)
        controller.importSubLink("https://sub.example.com/link")
        await(state) { it.subLinkMode && it.nodes.size == 2 }
        fetcher.failure = SubLinkException(SubLinkErrorKind.FETCH_FAILED)
        controller.sync()
        await(state) { it.error?.contains("同步失败") == true && !it.syncing }
        assertEquals(2, state().nodes.size)
        assertTrue(state().subLinkMode)
    }

    @Test
    fun urlValidation() {
        assertEquals(
            "https://sub.example.com/x",
            validateSubLinkUrl(" https://sub.example.com/x#frag ").toString(),
        )
        assertEquals(
            "http://127.0.0.1:18080/sub",
            validateSubLinkUrl("http://127.0.0.1:18080/sub").toString(),
        )
        for (bad in listOf(
            "http://sub.example.com/x",
            "https://user:pw@sub.example.com/x",
            "https://192.168.1.1/x",
            "https://10.0.0.5/x",
            "ftp://sub.example.com/x",
            "not a url",
            "",
        )) {
            assertFailsWith<SubLinkException>("should reject: $bad") {
                validateSubLinkUrl(bad)
            }
        }
    }
}

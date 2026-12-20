package com.flylink.shared.core

import com.flylink.shared.core.domain.Account
import com.flylink.shared.core.domain.ApiError
import com.flylink.shared.core.domain.Node
import com.flylink.shared.core.domain.NodeSource
import com.flylink.shared.core.domain.Subscription
import com.flylink.shared.core.domain.SubscriptionStatus
import com.flylink.shared.core.domain.selectPreferredNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour preserved from the app-shell state machine after extraction. */
class ConnectionStateTest {
    @Test
    fun happyPathConnectAndDisconnect() {
        var s: ConnectionState = ConnectionState.Disconnected
        s = s.transition(ConnectionEvent.CONNECT_REQUESTED)
        assertEquals(ConnectionState.Connecting, s)
        s = s.transition(ConnectionEvent.ENGINE_CONNECTED)
        assertEquals(ConnectionState.Connected, s)
        s = s.transition(ConnectionEvent.DISCONNECT_REQUESTED)
        assertEquals(ConnectionState.Disconnecting, s)
        s = s.transition(ConnectionEvent.ENGINE_DISCONNECTED)
        assertEquals(ConnectionState.Disconnected, s)
    }

    @Test
    fun failureFromConnectingAndRetry() {
        val failed = ConnectionState.Connecting
            .transition(ConnectionEvent.ENGINE_FAILED, "helper unreachable")
        assertEquals(ConnectionState.Failed("helper unreachable"), failed)
        assertEquals(
            ConnectionState.Connecting,
            failed.transition(ConnectionEvent.CONNECT_REQUESTED),
        )
    }

    @Test
    fun illegalTransitionsAreIgnored() {
        assertEquals(
            ConnectionState.Disconnected,
            ConnectionState.Disconnected.transition(ConnectionEvent.ENGINE_CONNECTED),
        )
        assertEquals(
            ConnectionState.Connected,
            ConnectionState.Connected.transition(ConnectionEvent.CONNECT_REQUESTED),
        )
        assertEquals(
            ConnectionState.Disconnecting,
            ConnectionState.Disconnecting.transition(ConnectionEvent.CONNECT_REQUESTED),
        )
    }

    @Test
    fun cancelWhileConnecting() {
        assertEquals(
            ConnectionState.Disconnecting,
            ConnectionState.Connecting.transition(ConnectionEvent.DISCONNECT_REQUESTED),
        )
    }

    @Test
    fun failureHintDistinguishesEngineGrantAndNode() {
        // Engine not started: never suggest switching nodes.
        val engine = connectionFailureHint("引擎服务未运行")
        assertTrue(engine.contains("引擎服务未启动"))
        assertFalse(engine.contains("切换节点"))
        val grant = connectionFailureHint("GRANT_INVALID 连接授权无效")
        assertTrue(grant.contains("授权"))
        assertFalse(grant.contains("切换节点"))
        val node = connectionFailureHint("节点连接超时")
        assertTrue(node.contains("切换节点"))
    }
}

class DomainModelTest {
    @Test
    fun maskedEmailNeverShowsRawAddress() {
        assertEquals("y***@example.com", Account("1", "yi@example.com").maskedEmail())
        assertEquals("***", Account("1", "not-an-email").maskedEmail())
    }

    @Test
    fun subscriptionUsabilityAndRemaining() {
        val sub = Subscription(
            id = "s1", planName = "50GB", totalBytes = 100, usedBytes = 40,
            expiresAtEpochMs = 2_000, status = SubscriptionStatus.ACTIVE,
        )
        assertEquals(60, sub.remainingBytes)
        assertEquals(0.4, sub.usageRatio)
        assertTrue(sub.isUsable(nowEpochMs = 1_000))
        assertFalse(sub.isUsable(nowEpochMs = 2_000))
        assertFalse(sub.copy(usedBytes = 100).isUsable(nowEpochMs = 1_000))
        assertFalse(
            sub.copy(status = SubscriptionStatus.DISABLED).isUsable(nowEpochMs = 1_000),
        )
        assertEquals(0.0, sub.copy(totalBytes = 0, usedBytes = 0).usageRatio)
    }

    @Test
    fun preferredNodePrefersEnabledVlessOwn() {
        val nodes = listOf(
            Node("1", "b-third-vless", "JP", "vless", NodeSource.THIRD_PARTY, true),
            Node("2", "a-own-trojan", "JP", "trojan", NodeSource.OWN, true),
            Node("3", "c-own-vless", "SG", "vless", NodeSource.OWN, true),
            Node("4", "d-disabled-vless", "JP", "vless", NodeSource.OWN, false),
        )
        assertEquals("3", selectPreferredNode(nodes)?.id)
        assertNull(selectPreferredNode(nodes.map { it.copy(enabled = false) }))
        assertNull(selectPreferredNode(emptyList()))
    }

    @Test
    fun apiErrorPlainMessages() {
        assertEquals(
            "登录已过期，请重新登录。",
            ApiError("SESSION_EXPIRED", "raw", false).plainMessage(),
        )
        assertEquals(
            "操作失败，请稍后再试。",
            ApiError("WHATEVER", "", true).plainMessage(),
        )
    }
}

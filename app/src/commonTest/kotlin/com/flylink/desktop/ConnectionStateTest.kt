package com.flylink.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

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
}

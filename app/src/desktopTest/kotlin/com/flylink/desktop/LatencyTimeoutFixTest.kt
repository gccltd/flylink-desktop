package com.flylink.desktop

import com.flylink.desktop.account.InterfaceCandidate
import com.flylink.desktop.account.DirectOutcome
import com.flylink.desktop.account.PhysicalDirect
import com.flylink.desktop.account.selectPhysicalInterfaces
import java.io.File
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Yi 2026-12-22: every node latency test timed out after the
 * TUN-bypass probe landed. Root causes pinned here: direct DNS
 * shared the probe's 5s budget and walked servers sequentially
 * (eating it all before any handshake), and every probe was
 * bound to a single ranked physical interface (one wrong pick
 * blackholed all nodes).
 */
class LatencyTimeoutFixTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText().replace("\r\n", "\n")
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    @Test
    fun dnsBudgetSeparateFromHandshake() {
        val probe = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/NodeLatencyProbe.kt",
        )
        assertTrue("DNS_BUDGET_MS" in probe)
        assertTrue("val handshakeStarted = System.nanoTime()" in probe)
        // Resolve must not be given the handshake timeout.
        assertTrue("resolve(\n            endpoint.server,\n            timeoutMs" !in probe)
    }

    @Test
    fun dnsRacesAndCaches() {
        val direct = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/PhysicalDirectProbe.kt",
        )
        assertTrue("dnsCache" in direct)
        assertTrue("racePool" in direct)
        assertTrue("currentPhysicalInterfaces().take(3)" in direct)
        // Both Windows bind modes race.
        assertTrue("forceInterface = true" in direct)
        assertTrue("forceInterface = false" in direct)
    }

    @Test
    fun physicalCandidatesRankedTunExcluded() {
        fun candidate(
            name: String,
            display: String,
            addr: String,
            index: Int,
        ) = InterfaceCandidate(
            index = index,
            name = name,
            displayName = display,
            isVirtual = false,
            isLoopback = false,
            isUp = true,
            supportsMulticast = true,
            mtu = 1500,
            addresses = listOf(InetAddress.getByName(addr)),
        )
        val ranked = selectPhysicalInterfaces(
            listOf(
                candidate("Meta Tunnel", "Meta Tunnel", "198.18.0.1", 30),
                candidate("WLAN", "Intel Wi-Fi 6", "192.168.1.20", 12),
                candidate("Ethernet", "Realtek Ethernet", "192.168.1.30", 7),
            ),
        )
        assertEquals(2, ranked.size)
        assertTrue(ranked.none { it.index == 30 })
    }

    @Test
    fun raceWaitsForSlowOkAfterFastFailure() {
        // Regression: completed futures were re-counted, so a
        // fast wrong-interface failure ended the race in ~60ms
        // and all TCP nodes reported Failed (Yi v0.1.1).
        val outcome = PhysicalDirect.raceDirectOutcomes(
            listOf(
                { DirectOutcome.FAILED },
                { Thread.sleep(300); DirectOutcome.OK },
            ),
            timeoutMs = 5_000,
        )
        assertEquals(DirectOutcome.OK, outcome)
    }

    @Test
    fun raceReportsRefusedOnlyAfterAllAttemptsFinish() {
        val outcome = PhysicalDirect.raceDirectOutcomes(
            listOf(
                { DirectOutcome.REFUSED },
                { Thread.sleep(200); DirectOutcome.FAILED },
            ),
            timeoutMs = 5_000,
        )
        assertEquals(DirectOutcome.REFUSED, outcome)
    }

    @Test
    fun directFailureFallsBackToSystemRoute() {
        // Yi 2026-12-23 v0.1.2: usable VLESS nodes all Failed
        // direct, HY2/TUIC seconds. Fallback + 120ms QUIC
        // retransmit + hidden install actions pinned.
        val probe = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/NodeLatencyProbe.kt",
        )
        // Yi 2026-12-23: all third-party nodes timed out under
        // the serial fallback chain. Paths race in parallel,
        // DNS merges direct + DoH, proxy CONNECT is an attempt.
        assertTrue("raceAttempts(attempts)" in probe)
        assertTrue("resolveMerged(endpoint.server)" in probe)
        assertTrue("probeTcpViaSystemProxy(endpoint.server, endpoint.port)" in probe)
        assertTrue("probeTcpHost(endpoint.server, endpoint.port)" in probe)
        val direct = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/PhysicalDirectProbe.kt",
        )
        assertTrue("minOf(left, 120)" in direct)
        val msi = source("../windows/ci/Build-Msi.ps1")
        assertTrue("kill-gui" in msi)
        assertTrue("ExeCommand=\"taskkill" !in msi)
    }
}

package com.flylink.desktop

import com.flylink.desktop.account.InterfaceCandidate
import com.flylink.desktop.account.DirectOutcome
import com.flylink.desktop.account.PhysicalDirect
import com.flylink.desktop.account.selectPhysicalInterfaces
import java.io.File
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertTrue("val startedAt = System.nanoTime()" in probe)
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
        // v0.1.13: Windows has ONE bind mode — IP_UNICAST_IF
        // forced + source-bound. The unforced mode that could
        // ride the TUN and answer in 1ms must not exist.
        assertFalse("forceInterface" in direct)
        assertTrue("IP_UNICAST_IF" in direct)
        assertTrue("DirectOutcome.NO_DIRECT_PATH" in direct)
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
    fun directOnlyNoSystemProxyDohOrUnboundPath() {
        // Yi 2026-12-23 v0.1.13: the parallel race (system
        // route / hostname / system-proxy CONNECT / DoH via
        // system proxy) let a local TUN answer in 1ms and win.
        // Production latency is physical-direct ONLY; no
        // direct path means 失败·无法直连测速, never fake ms.
        val probe = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/NodeLatencyProbe.kt",
        )
        val direct = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/PhysicalDirectProbe.kt",
        )
        // No system proxy / DoH machinery in either probe file.
        for (forbidden in listOf(
            "windowsSystemProxyEndpoint",
            "systemProxySelector",
            "sendWithDirectFallback",
            "resolveViaDoh",
            "DOH_PROVIDERS",
            "dns-query",
            "probeTcpViaSystemProxy",
            "probeTcpHost",
            "resolveMerged",
            "socks5Connect",
            "httpConnect",
        )) {
            assertFalse(forbidden in probe, forbidden)
            assertFalse(forbidden in direct, forbidden)
        }
        // DNS: bound direct UDP only, no system resolver race.
        assertFalse("getAllByName" in direct)
        assertTrue("PhysicalDirect.resolveDirect" in probe)
        assertTrue("fun resolveDirect" in direct)
        // Production section dials nothing unbound: only
        // PhysicalDirect TCP/UDP attempts race.
        val production = probe.substringAfter("// Production:")
            .substringBefore("private fun raceAttempts")
        assertFalse("Socket(" in production, production)
        assertFalse("DatagramSocket(" in production, production)
        assertFalse("getAllByName" in production, production)
        assertTrue("PhysicalDirect.tcp" in production)
        assertTrue("PhysicalDirect.udpExchange" in production)
        assertTrue("LatencyFailReason.NO_DIRECT_PATH" in production)
        // Windows: egress force + source bind, either failure
        // is unavailable; no optional/unforced mode remains.
        assertFalse("forceInterface" in direct)
        assertTrue("lib.setsockopt(" in direct)
        assertTrue("lib.bind(s, bindAddr" in direct)
        assertTrue("local == null" in direct)
        // QUIC retransmit slice + hidden install actions pinned.
        assertTrue("minOf(left, 120)" in direct)
        val msi = source("../windows/ci/Build-Msi.ps1")
        assertTrue("kill-gui" in msi)
        assertTrue("ExeCommand=\"taskkill" !in msi)
    }

    @Test
    fun raceNoDirectPathOnlyWhenEveryAttemptCannotBind() {
        // All bind/force failures -> NO_DIRECT_PATH (shows
        // 失败·无法直连测速, no ms).
        assertEquals(
            DirectOutcome.NO_DIRECT_PATH,
            PhysicalDirect.raceDirectOutcomes(
                listOf(
                    { DirectOutcome.NO_DIRECT_PATH },
                    { DirectOutcome.NO_DIRECT_PATH },
                ),
                timeoutMs = 5_000,
            ),
        )
        // A bound attempt that timed out / was refused proves
        // a direct path existed and outranks bind failures.
        assertEquals(
            DirectOutcome.TIMEOUT,
            PhysicalDirect.raceDirectOutcomes(
                listOf(
                    { DirectOutcome.NO_DIRECT_PATH },
                    { DirectOutcome.TIMEOUT },
                ),
                timeoutMs = 5_000,
            ),
        )
        assertEquals(
            DirectOutcome.REFUSED,
            PhysicalDirect.raceDirectOutcomes(
                listOf(
                    { DirectOutcome.NO_DIRECT_PATH },
                    { DirectOutcome.REFUSED },
                ),
                timeoutMs = 5_000,
            ),
        )
        // Bound-but-failed is unreachable, not no-direct-path.
        assertEquals(
            DirectOutcome.FAILED,
            PhysicalDirect.raceDirectOutcomes(
                listOf(
                    { DirectOutcome.NO_DIRECT_PATH },
                    { DirectOutcome.FAILED },
                ),
                timeoutMs = 5_000,
            ),
        )
    }

}

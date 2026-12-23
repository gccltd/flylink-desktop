package com.flylink.desktop

import com.flylink.desktop.account.DirectOutcome
import com.flylink.desktop.account.DirectResult
import com.flylink.desktop.account.InterfaceCandidate
import com.flylink.desktop.account.PhysicalDirect
import com.flylink.desktop.account.acceptOrdinaryResult
import com.flylink.desktop.account.hasActiveTunnel
import com.flylink.desktop.account.unicastIfOptionBytes
import java.io.File
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Yi 2026-12-23 v0.1.13 screenshot: every node failed —
 * VLESS 失败·不可达, hy2/tuic 超时·无响应. Root cause: the
 * JDK's Windows NetworkInterface.index is the adapter's
 * Ipv6IfIndex, not its IPv4 IfIndex, so IP_UNICAST_IF forced
 * egress onto a wrong/nonexistent IPv4 interface while
 * setsockopt/bind succeeded (connect unreachable, UDP
 * blackholed), and v0.1.13 had deleted every fallback.
 * v0.1.14: true index from GetAdaptersAddresses + bound
 * first + ordinary-direct fallback + <3ms local-answer
 * rejection while a TUN is active + DoH DNS fallback.
 */
class V0114LatencyFallbackTest {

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
    fun unicastIfOptionByteOrder() {
        // IPv4: network byte order (MSDN). Index 12 -> 0.0.0.12.
        assertTrue(
            unicastIfOptionBytes(12, ipv6 = false)
                .contentEquals(byteArrayOf(0, 0, 0, 12)),
        )
        assertTrue(
            unicastIfOptionBytes(0x01020304, ipv6 = false)
                .contentEquals(byteArrayOf(1, 2, 3, 4)),
        )
        // IPv6: host byte order (little-endian on x64 Windows).
        assertTrue(
            unicastIfOptionBytes(12, ipv6 = true)
                .contentEquals(byteArrayOf(12, 0, 0, 0)),
        )
    }

    @Test
    fun ordinaryAnswerAcceptance() {
        // No TUN: even a fast ordinary answer is real.
        assertTrue(acceptOrdinaryResult(1, tunnelActive = false))
        assertTrue(acceptOrdinaryResult(0, tunnelActive = false))
        // TUN up: <3ms is the local stack, rejected.
        assertFalse(acceptOrdinaryResult(1, tunnelActive = true))
        assertFalse(acceptOrdinaryResult(2, tunnelActive = true))
        // TUN up but a real round trip: accepted.
        assertTrue(acceptOrdinaryResult(3, tunnelActive = true))
        assertTrue(acceptOrdinaryResult(80, tunnelActive = true))
    }

    @Test
    fun activeTunnelDetection() {
        fun candidate(
            name: String,
            display: String,
            addr: String,
            up: Boolean = true,
        ) = InterfaceCandidate(
            index = 1,
            name = name,
            displayName = display,
            isVirtual = false,
            isLoopback = false,
            isUp = up,
            supportsMulticast = true,
            mtu = 1500,
            addresses = listOf(InetAddress.getByName(addr)),
        )
        assertFalse(
            hasActiveTunnel(
                listOf(candidate("WLAN", "Intel Wi-Fi 6", "192.168.1.20")),
            ),
        )
        assertTrue(
            hasActiveTunnel(
                listOf(
                    candidate("WLAN", "Intel Wi-Fi 6", "192.168.1.20"),
                    candidate("Meta Tunnel", "Meta Tunnel", "198.18.0.1"),
                ),
            ),
        )
        // A down TUN adapter captures nothing.
        assertFalse(
            hasActiveTunnel(
                listOf(
                    candidate(
                        "Meta Tunnel", "Meta Tunnel", "198.18.0.1",
                        up = false,
                    ),
                ),
            ),
        )
    }

    @Test
    fun raceRejectsLocalAnswerKeepsWaitingForRealOk() {
        val result = PhysicalDirect.raceDirectResults(
            listOf(
                { DirectResult(DirectOutcome.OK, 1) },
                {
                    Thread.sleep(200)
                    DirectResult(DirectOutcome.OK, 80)
                },
            ),
            timeoutMs = 5_000,
        ) { acceptOrdinaryResult(it.elapsedMs, tunnelActive = true) }
        assertEquals(DirectOutcome.OK, result.outcome)
        assertEquals(80L, result.elapsedMs)
    }

    @Test
    fun raceAllLocalAnswersReportLocalAnswer() {
        val result = PhysicalDirect.raceDirectResults(
            listOf(
                { DirectResult(DirectOutcome.OK, 1) },
                { DirectResult(DirectOutcome.OK, 2) },
            ),
            timeoutMs = 5_000,
        ) { acceptOrdinaryResult(it.elapsedMs, tunnelActive = true) }
        assertEquals(DirectOutcome.LOCAL_ANSWER, result.outcome)
    }

    @Test
    fun mergeStageResultsPrefersFallbackVerdict() {
        val boundTimeout = DirectResult(DirectOutcome.TIMEOUT, 1_500)
        val ordinaryOk = DirectResult(DirectOutcome.OK, 90)
        assertEquals(
            ordinaryOk,
            PhysicalDirect.mergeStageResults(boundTimeout, ordinaryOk),
        )
        // Bound unreachable + fallback refused: refused is real.
        assertEquals(
            DirectOutcome.REFUSED,
            PhysicalDirect.mergeStageResults(
                DirectResult(DirectOutcome.FAILED, 10),
                DirectResult(DirectOutcome.REFUSED, 90),
            ).outcome,
        )
        // Bound timeout outranks fallback generic failure.
        assertEquals(
            DirectOutcome.TIMEOUT,
            PhysicalDirect.mergeStageResults(
                boundTimeout,
                DirectResult(DirectOutcome.FAILED, 10),
            ).outcome,
        )
        // Rejected local answer is reported, not hidden.
        assertEquals(
            DirectOutcome.LOCAL_ANSWER,
            PhysicalDirect.mergeStageResults(
                DirectResult(DirectOutcome.NO_DIRECT_PATH, 0),
                DirectResult(DirectOutcome.LOCAL_ANSWER, 1),
            ).outcome,
        )
    }

    @Test
    fun boundStageBudgetLeavesFallbackTime() {
        assertEquals(1_500, PhysicalDirect.boundStageBudgetMs(5_000))
        assertEquals(500, PhysicalDirect.boundStageBudgetMs(1_000))
        assertTrue(PhysicalDirect.boundStageBudgetMs(5_000) < 5_000)
    }

    @Test
    fun trueIndexSourceAndDohFallbackPinned() {
        val direct = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/PhysicalDirectProbe.kt",
        )
        // True per-family index via iphlpapi, matched by
        // source IP; JDK index never forced for IPv4.
        assertTrue("GetAdaptersAddresses" in direct)
        assertTrue("OFF_IF_INDEX = 4L" in direct)
        assertTrue("OFF_IPV6_IF_INDEX = 108L" in direct)
        assertTrue("WindowsAdapterIndices.indexFor(local!!)" in direct)
        // Readback after setsockopt.
        assertTrue("readback.getInt(0) != index" in direct)
        // DNS fallback: DoH literal IPs, NO_PROXY.
        assertTrue("Proxy.NO_PROXY" in direct)
        assertTrue("https://1.1.1.1/dns-query" in direct)
        assertTrue("https://8.8.8.8/dns-query" in direct)
        // Version bump.
        assertEquals("0.1.16", FlinkAppVersion)
    }
}

package com.flylink.desktop

import com.flylink.desktop.account.rejectLocalAnswer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Yi 2026-12-23 v0.1.15: v0.1.14 latency still failed every
 * node (VLESS 不可达, hy2/tuic 超时) despite the true-index
 * fix + ordinary-direct fallback. Why the fallback did not
 * rescue it:
 *
 * 1. DNS gatekeeper: resolveDirect ran bound UDP first and
 *    DoH only when the answer was empty. A poisoned-but-
 *    public UDP/53 answer (routine on Yi's network, the
 *    v0.1.12 root cause) is not empty, so DoH never ran and
 *    bound + ordinary paths alike dialed the poisoned IP.
 *    The literal-IP NO_PROXY DoH was also weaker than the
 *    v0.1.12 providers (no alidns/doh.pub, no system-proxy
 *    route; 1.1.1.1/8.8.8.8 direct often blocked).
 * 2. Deleted live paths: v0.1.13 removed the system-proxy
 *    CONNECT/SOCKS and hostname paths and v0.1.14 never
 *    restored them. Connected + Kill Switch on, WFP blocks
 *    GUI physical egress to any non-current node (block-all)
 *    and outside DNS; permits are TUN interface, endpoint
 *    /32 and loopback only. Bound/ordinary direct are
 *    blocked by construction (TCP 不可达, UDP 超时 — Yi's
 *    exact symptom), TUN ordinary answers <3ms are rejected
 *    as local, and the loopback proxy route that stays live
 *    did not exist.
 * 3. Sequential staging: ordinary only started after the
 *    1.5s bound stage, per address.
 *
 * v0.1.15 restores the v0.1.12 multi-path parallel race Yi
 * measured all-normal (bound direct as one racer with the
 * true index, system-route IP, hostname, system proxy;
 * DNS direct + multi-provider DoH merged in parallel, DoH
 * first), with <3ms ordinary answers rejected inside the
 * race while a TUN is up so connected shows a real round
 * trip, never a fake 1ms.
 */
class V0115LatencyRevertTest {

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
    fun localAnswerRejectedOnlyUnderTunnel() {
        // Connected (TUN up): fake 1ms rejected, race waits
        // for a real path.
        assertEquals(
            NodeLatency.Failed(LatencyFailReason.LOCAL_ANSWER),
            rejectLocalAnswer(NodeLatency.Ok(1), tunnelActive = true),
        )
        assertEquals(
            NodeLatency.Failed(LatencyFailReason.LOCAL_ANSWER),
            rejectLocalAnswer(NodeLatency.Ok(2), tunnelActive = true),
        )
        // Connected, real round trip: stands.
        assertEquals(
            NodeLatency.Ok(80),
            rejectLocalAnswer(NodeLatency.Ok(80), tunnelActive = true),
        )
        assertEquals(
            NodeLatency.Ok(3),
            rejectLocalAnswer(NodeLatency.Ok(3), tunnelActive = true),
        )
        // Not connected: even a fast answer is real.
        assertEquals(
            NodeLatency.Ok(1),
            rejectLocalAnswer(NodeLatency.Ok(1), tunnelActive = false),
        )
        // Non-Ok results pass through untouched.
        assertEquals(
            NodeLatency.Timeout(LatencyFailReason.NO_ANSWER),
            rejectLocalAnswer(
                NodeLatency.Timeout(LatencyFailReason.NO_ANSWER),
                tunnelActive = true,
            ),
        )
    }

    @Test
    fun v0112RacePathsAndMergedDnsPinned() {
        val probe = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/NodeLatencyProbe.kt",
        )
        // Parallel race, bound as one racer (boundOnly), not
        // a sequential gatekeeper stage.
        assertTrue("boundOnly = true" in probe)
        assertTrue("raceAttempts(attempts)" in probe)
        // System-route IP + hostname + system proxy paths.
        assertTrue("probeTcp(listOf(address)" in probe)
        assertTrue("probeQuic(listOf(address)" in probe)
        assertTrue("probeTcpHost(endpoint.server" in probe)
        assertTrue("probeQuicHost(endpoint.server" in probe)
        assertTrue("probeTcpViaSystemProxy(endpoint.server" in probe)
        // <3ms gate on ordinary routes.
        assertTrue("rejectLocalAnswer(result, tunnelActive)" in probe)
        // Merged parallel DNS, DoH providers incl. domestic,
        // via system proxy selector + direct fallback.
        assertTrue("resolveMerged(endpoint.server)" in probe)
        assertTrue("https://1.1.1.1/dns-query" in probe)
        assertTrue("https://8.8.8.8/dns-query" in probe)
        assertTrue("https://dns.alidns.com/dns-query" in probe)
        assertTrue("https://doh.pub/dns-query" in probe)
        assertTrue("systemProxySelector()" in probe)
        assertTrue("sendWithDirectFallback" in probe)
        // LAN-scan guard covers hostname/proxy paths too.
        assertTrue("isNonPublicLiteral(endpoint.server)" in probe)
        // Version bump.
        assertEquals("0.1.15", FlinkAppVersion)
    }
}

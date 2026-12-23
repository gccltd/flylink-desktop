package com.flylink.desktop

import com.flylink.desktop.account.NodeLatencyProbe
import com.flylink.desktop.account.isVersionNegotiation
import com.flylink.desktop.account.quicVersionProbePacket
import com.flylink.shared.core.account.NodeEndpoint
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Node latency (Yi 2026-12-22): 收藏列改为延迟列 + 延迟测试, and
 * settings/nav text black. Probe tests run real loopback sockets —
 * the measured values are genuine round trips, never fixtures
 * dressed up as results. Loopback needs the probe's test seam;
 * production probes public addresses only.
 */
class NodeLatencyTest {

    @Test
    fun tcpProbeMeasuresRealHandshake() {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptor = thread(isDaemon = true) {
                runCatching { server.accept().close() }
            }
            val probe = NodeLatencyProbe(
                timeoutMs = 3_000, allowNonPublic = true,
            )
            val result = probe.probe(
                NodeEndpoint("vless", "127.0.0.1", server.localPort),
            )
            assertTrue(result is NodeLatency.Ok, "expected Ok, got $result")
            assertTrue(result.ms >= 1)
            acceptor.join(2_000)
        }
    }

    @Test
    fun tcpProbeRefusedIsFailedNotFakeMs() {
        val port = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            .use { it.localPort }
        val probe = NodeLatencyProbe(timeoutMs = 3_000, allowNonPublic = true)
        val result = probe.probe(NodeEndpoint("ss", "127.0.0.1", port))
        assertTrue(result is NodeLatency.Failed, "expected Failed, got $result")
    }

    @Test
    fun productionProbeRefusesNonPublicAddresses() {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            // Default probe: loopback must fail closed so a
            // subscription can never scan the LAN.
            val result = NodeLatencyProbe(timeoutMs = 1_000).probe(
                NodeEndpoint("vless", "127.0.0.1", server.localPort),
            )
            // v0.1.13: no direct path by policy, never fake ms.
            assertEquals(
                NodeLatency.Failed(LatencyFailReason.NO_DIRECT_PATH),
                result,
            )
        }
    }

    @Test
    fun quicProbeMeasuresVersionNegotiationRoundTrip() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                val buffer = ByteArray(2048)
                val request = DatagramPacket(buffer, buffer.size)
                runCatching {
                    server.receive(request)
                    // Build a VN reply: version 0, IDs swapped.
                    val data = request.data
                    var i = 5
                    val dcidLen = data[i++].toInt() and 0xFF
                    val dcid = data.copyOfRange(i, i + dcidLen); i += dcidLen
                    val scidLen = data[i++].toInt() and 0xFF
                    val scid = data.copyOfRange(i, i + scidLen)
                    val reply = ByteArray(1 + 4 + 1 + scid.size + 1 + dcid.size + 4)
                    var j = 0
                    reply[j++] = 0xC0.toByte()
                    repeat(4) { reply[j++] = 0 }
                    reply[j++] = scid.size.toByte()
                    scid.copyInto(reply, j); j += scid.size
                    reply[j++] = dcid.size.toByte()
                    dcid.copyInto(reply, j); j += dcid.size
                    // One supported version (QUIC v1).
                    reply[j++] = 0; reply[j++] = 0
                    reply[j++] = 0; reply[j] = 1
                    server.send(
                        DatagramPacket(
                            reply, reply.size,
                            request.address, request.port,
                        ),
                    )
                }
            }
            val probe = NodeLatencyProbe(
                timeoutMs = 3_000, allowNonPublic = true,
            )
            val result = probe.probe(
                NodeEndpoint("hysteria2", "127.0.0.1", server.localPort),
            )
            assertTrue(result is NodeLatency.Ok, "expected Ok, got $result")
            responder.join(2_000)
        }
    }

    @Test
    fun quicProbeSilentServerIsHonestTimeout() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            val probe = NodeLatencyProbe(
                timeoutMs = 400, allowNonPublic = true,
            )
            val result = probe.probe(
                NodeEndpoint("tuic", "127.0.0.1", server.localPort),
            )
            assertTrue(result is NodeLatency.Timeout, "expected Timeout, got $result")
        }
    }

    @Test
    fun versionNegotiationValidationRejectsForeignPackets() {
        val dcid = ByteArray(8) { it.toByte() }
        val scid = ByteArray(8) { (it + 8).toByte() }
        val probePacket = quicVersionProbePacket(dcid, scid)
        assertEquals(1200, probePacket.size)
        // Our own probe packet is not a VN reply (version != 0).
        assertFalse(
            isVersionNegotiation(probePacket, probePacket.size, dcid, scid),
        )
        // Random bytes are not a VN reply either.
        assertFalse(isVersionNegotiation(ByteArray(64), 64, dcid, scid))
    }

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
    fun settingsAndNavTextAreBlackAndLatencyColumnReplacesFavorite() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        // Nav: unselected/help/person text black, selected blue.
        assertTrue("0xFF344963" !in app)
        // Icon-only help/latency/sync, feedback only never rotates (Yi 2026-12-23).
        assertTrue("FlinkIcon.CircleHelp, 20, FlinkColors.Ink" in app)
        assertTrue("SpinningFlinkIcon" !in app)
        assertTrue("color = FlinkColors.Ink, style = FlinkType.PersonSub" in app)
        assertTrue(
            "color = if (selected) Color(0xFF074AC1) else FlinkColors.Ink" in app,
        )
        // Settings slice: no grey text tokens remain.
        val settings = app.substringAfter("private fun SettingsScreen(")
            .substringBefore("private fun NoPlanScreen(")
        assertTrue("FlinkColors.Secondary" !in settings, settings)
        assertTrue("FlinkColors.Placeholder" !in settings)
        assertTrue("FlinkColors.Muted" !in settings)
        // Selected/link blue survives in settings.
        assertTrue("color = FlinkColors.Brand" in settings)
        // Nodes: 延迟 column + test entry, no favorite star column.
        assertTrue("tr(\"延迟\", \"Latency\")" in app)
        assertTrue("FlinkIcon.Gauge, account.latencyTesting" in app)
        assertTrue("tr(\"收藏\", \"Favorite\")" !in app)
        assertTrue("StarGlyph" !in app)
        assertTrue("tr(\"延迟优先\", \"Lowest latency\")" in app)
    }

    @Test
    fun systemProxyEndpointParsesSocksEntries() {
        // Yi 2026-12-23: a socks= system-proxy entry never reached
        // the latency CONNECT fallback, so third-party nodes all
        // timed out while owned UDP nodes answered.
        val socks = parseSystemProxyEndpoint("socks=127.0.0.1:10808")
        assertEquals("127.0.0.1", socks?.host)
        assertEquals(10808, socks?.port)
        assertEquals(true, socks?.socks)
        val mixed = parseSystemProxyEndpoint(
            "http=127.0.0.1:7897;https=127.0.0.1:7897;socks=127.0.0.1:7897",
        )
        assertEquals(7897, mixed?.port)
        assertEquals(false, mixed?.socks)
        val bare = parseSystemProxyEndpoint("127.0.0.1:7897")
        assertEquals(false, bare?.socks)
        assertEquals(null, parseSystemProxyEndpoint(""))
        assertEquals(null, parseSystemProxyEndpoint("socks=no-port"))
    }

    @Test
    fun failureReasonsAreClassifiedNotBareTimeout() {
        assertEquals(
            "·DNS",
            latencyReasonSuffix(LatencyFailReason.DNS),
        )
        assertEquals(
            LatencyFailReason.REFUSED,
            NodeLatency.Failed(LatencyFailReason.REFUSED).reason,
        )
        assertTrue(
            NodeLatency.Timeout(LatencyFailReason.NO_ANSWER) !=
                NodeLatency.Timeout(LatencyFailReason.PROXY),
        )
        // v0.1.13: bind/force failure reads 失败·无法直连测速
        // with no ms number attached.
        assertEquals(
            "·无法直连测速",
            latencyReasonSuffix(LatencyFailReason.NO_DIRECT_PATH),
        )
        assertEquals(
            "失败·无法直连测速",
            "失败" + latencyReasonSuffix(
                NodeLatency.Failed(
                    LatencyFailReason.NO_DIRECT_PATH,
                ).reason,
            ),
        )
    }
}

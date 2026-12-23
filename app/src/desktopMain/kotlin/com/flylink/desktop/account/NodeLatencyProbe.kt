package com.flylink.desktop.account

import com.flylink.desktop.LatencyFailReason
import com.flylink.desktop.NodeLatency
import com.flylink.shared.core.account.NodeEndpoint
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Real node latency probe (Yi 2026-12-22). Nothing here estimates:
 *
 * - TCP protocols (ss / vless / trojan / …): time to resolve the
 *   node host and complete a TCP handshake to its port. The socket
 *   closes immediately; no proxy bytes are sent and no credential
 *   is involved.
 * - QUIC protocols (hysteria2 / tuic): a QUIC long-header packet
 *   carrying a reserved version (RFC 9000 §15 grease pattern) is
 *   sent over UDP; a QUIC server answers with a Version
 *   Negotiation packet, and the round trip is the latency. A
 *   server that silently drops it reports an honest timeout.
 *
 * Production probes ONLY through the physical interface,
 * bypassing TUN/proxy routing + fake-IP DNS (see
 * PhysicalDirectProbe). Yi 2026-12-23 v0.1.13: the earlier
 * parallel race (system route / hostname / system-proxy
 * CONNECT / DoH) let a local TUN answer in 1ms and win, so
 * every non-direct path is deleted. If no physical interface
 * can be bound + egress-forced, the result is
 * Failed(NO_DIRECT_PATH) — 失败·无法直连测速, never a
 * tunnel-measured ms. DNS is direct UDP bound to the physical
 * interface; no system resolver, no DoH, no proxy.
 *
 * Only public addresses are probed: a subscription artifact must
 * never turn the client into a LAN port scanner, so loopback /
 * site-local / link-local / multicast resolutions fail closed.
 * Endpoints are memory-only (see NodeEndpoint) and never logged.
 */
class NodeLatencyProbe(
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    /** Test seam only: loopback fixtures. Production never sets it. */
    private val allowNonPublic: Boolean = false,
) {
    fun probe(endpoint: NodeEndpoint): NodeLatency {
        val started = System.nanoTime()
        if (allowNonPublic) {
            // Test seam only: loopback fixtures, plain sockets.
            val addresses = try {
                InetAddress.getAllByName(endpoint.server).toList()
            } catch (e: Exception) {
                return NodeLatency.Failed(LatencyFailReason.DNS)
            }
            if (addresses.isEmpty()) {
                return NodeLatency.Failed(LatencyFailReason.DNS)
            }
            return if (endpoint.protocol.lowercase() in UDP_PROTOCOLS) {
                probeQuic(addresses, endpoint.port, started)
            } else {
                probeTcp(addresses, endpoint.port, started)
            }
        }
        // Production: physical-interface direct only (v0.1.13).
        // DNS via bound direct UDP; TCP/QUIC via bound +
        // egress-forced sockets. No system route, no hostname
        // dial, no system proxy, no DoH — a TUN local answer
        // can never win a race that no longer exists.
        val addresses = when (
            val resolved = PhysicalDirect.resolveDirect(
                endpoint.server, DNS_BUDGET_MS,
            )
        ) {
            is DirectResolveResult.Addresses -> resolved.addresses
            DirectResolveResult.NoDirectPath -> return NodeLatency.Failed(
                LatencyFailReason.NO_DIRECT_PATH,
            )
            DirectResolveResult.DnsFailed -> return NodeLatency.Failed(
                LatencyFailReason.DNS,
            )
        }.filter { isPublicUnicast(it) }
            .sortedBy { it is java.net.Inet6Address }
            .take(6)
        if (addresses.isEmpty()) {
            return NodeLatency.Failed(LatencyFailReason.DNS)
        }
        val udp = endpoint.protocol.lowercase() in UDP_PROTOCOLS
        val attempts = addresses.map { address ->
            Callable<NodeLatency> {
                val startedAt = System.nanoTime()
                val outcome = if (udp) {
                    val dcid = ByteArray(8).also {
                        SecureRandom().nextBytes(it)
                    }
                    val scid = ByteArray(8).also {
                        SecureRandom().nextBytes(it)
                    }
                    PhysicalDirect.udpExchange(
                        address, endpoint.port,
                        quicVersionProbePacket(dcid, scid),
                        ATTEMPT_BUDGET_MS,
                    ) { data, len ->
                        isVersionNegotiation(data, len, dcid, scid)
                    }
                } else {
                    PhysicalDirect.tcp(
                        address, endpoint.port, ATTEMPT_BUDGET_MS,
                    )
                }
                when (outcome) {
                    DirectOutcome.OK -> NodeLatency.Ok(
                        elapsedMs(startedAt).coerceAtLeast(1),
                    )
                    DirectOutcome.TIMEOUT -> NodeLatency.Timeout(
                        LatencyFailReason.NO_ANSWER,
                    )
                    DirectOutcome.REFUSED -> NodeLatency.Failed(
                        LatencyFailReason.REFUSED,
                    )
                    DirectOutcome.NO_DIRECT_PATH -> NodeLatency.Failed(
                        LatencyFailReason.NO_DIRECT_PATH,
                    )
                    DirectOutcome.FAILED -> NodeLatency.Failed(
                        LatencyFailReason.UNREACHABLE,
                    )
                }
            }
        }
        return raceAttempts(attempts)
    }

    /** First Ok wins. Otherwise the most informative failure:
     *  a refusal or DNS failure says more than a bare timeout,
     *  and a timeout says more than unreachable. */
    private fun raceAttempts(
        attempts: List<Callable<NodeLatency>>,
    ): NodeLatency {
        if (attempts.isEmpty()) {
            return NodeLatency.Failed(LatencyFailReason.DNS)
        }
        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "flink-latency-race").apply { isDaemon = true }
        }
        try {
            val pending = attempts.map { pool.submit(it) }.toMutableList()
            val deadline = System.nanoTime() +
                RACE_BUDGET_MS * 1_000_000L
            var best: NodeLatency? = null
            fun rank(r: NodeLatency): Int = when (r) {
                is NodeLatency.Failed -> when (r.reason) {
                    LatencyFailReason.REFUSED -> 5
                    LatencyFailReason.DNS -> 4
                    // A bound attempt timing out (rank 3 below)
                    // proves a direct path existed, so it
                    // outranks another address's bind failure.
                    LatencyFailReason.NO_DIRECT_PATH -> 2
                    else -> 1
                }
                is NodeLatency.Timeout -> 3
                else -> 0
            }
            while (pending.isNotEmpty() && System.nanoTime() < deadline) {
                val iterator = pending.iterator()
                while (iterator.hasNext()) {
                    val future: Future<NodeLatency> = iterator.next()
                    if (!future.isDone) continue
                    iterator.remove()
                    val result =
                        runCatching { future.get() }.getOrNull()
                    if (result is NodeLatency.Ok) return result
                    if (result != null &&
                        (best == null || rank(result) > rank(best!!))
                    ) {
                        best = result
                    }
                }
                if (pending.isNotEmpty()) Thread.sleep(5)
            }
            if (pending.isNotEmpty() && best == null) {
                return NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
            }
            return best
                ?: NodeLatency.Failed(LatencyFailReason.UNREACHABLE)
        } finally {
            pool.shutdownNow()
        }
    }

    /** Test seam only (allowNonPublic loopback fixtures).
     *  Production never dials an unbound socket. */
    private fun probeTcp(
        addresses: List<InetAddress>,
        port: Int,
        started: Long,
    ): NodeLatency {
        var sawTimeout = false
        var sawRefused = false
        for (address in addresses) {
            val remaining = timeoutMs - elapsedMs(started)
            if (remaining <= 0) {
                return NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
            }
            try {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(address, port),
                        minOf(remaining, 5_000L).toInt().coerceAtLeast(1),
                    )
                }
                return NodeLatency.Ok(elapsedMs(started).coerceAtLeast(1))
            } catch (e: SocketTimeoutException) {
                sawTimeout = true
            } catch (e: ConnectException) {
                sawRefused = true
            } catch (e: Exception) {
                // Unreachable etc.; try the next address.
            }
        }
        return when {
            sawRefused -> NodeLatency.Failed(LatencyFailReason.REFUSED)
            sawTimeout ->
                NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
            else -> NodeLatency.Failed(LatencyFailReason.UNREACHABLE)
        }
    }

    /** Test seam only (allowNonPublic loopback fixtures).
     *  Production never sends from an unbound socket. */
    private fun probeQuic(
        addresses: List<InetAddress>,
        port: Int,
        started: Long,
    ): NodeLatency {
        val dcid = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val scid = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val packet = quicVersionProbePacket(dcid, scid)
        for (address in addresses) {
            val remaining = timeoutMs - elapsedMs(started)
            if (remaining <= 0) {
                return NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
            }
            try {
                DatagramSocket().use { socket ->
                    socket.connect(address, port)
                    val buffer = ByteArray(2048)
                    val deadline = System.nanoTime() +
                        remaining * 1_000_000L
                    while (System.nanoTime() < deadline) {
                        // Retransmit every 150ms: one lost VN
                        // packet/reply must not cost seconds.
                        socket.send(
                            DatagramPacket(packet, packet.size, address, port),
                        )
                        val slice = minOf(
                            150L,
                            (deadline - System.nanoTime()) / 1_000_000,
                        ).coerceAtLeast(1)
                        socket.soTimeout = slice.toInt()
                        val reply = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(reply)
                        } catch (e: SocketTimeoutException) {
                            continue
                        }
                        if (isVersionNegotiation(reply.data, reply.length, dcid, scid)) {
                            return NodeLatency.Ok(
                                elapsedMs(started).coerceAtLeast(1),
                            )
                        }
                        // Unrelated datagram: keep waiting until the
                        // socket timeout fires.
                    }
                }
            } catch (e: SocketTimeoutException) {
                // No answer from this address within the budget.
            } catch (e: Exception) {
                // ICMP unreachable surfaces here on some platforms;
                // that is a real failure, not a timeout.
                return NodeLatency.Failed(LatencyFailReason.UNREACHABLE)
            }
        }
        return NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
    }

    private fun elapsedMs(started: Long): Long =
        (System.nanoTime() - started) / 1_000_000

    companion object {
        const val DEFAULT_TIMEOUT_MS = 6_000
        const val DNS_BUDGET_MS = 2_500L
        const val ATTEMPT_BUDGET_MS = 5_000
        const val RACE_BUDGET_MS = 7_000L
        private val UDP_PROTOCOLS = setOf("hysteria2", "hy2", "tuic")
    }
}

/**
 * QUIC Initial-shaped long header with a reserved version, padded
 * to 1200 bytes (RFC 9000 §14.1: clients expand Initial packets).
 * The server cannot speak the reserved version, so it must answer
 * Version Negotiation echoing our connection IDs swapped.
 */
internal fun quicVersionProbePacket(dcid: ByteArray, scid: ByteArray): ByteArray {
    val packet = ByteArray(1200)
    var i = 0
    packet[i++] = 0xC0.toByte() // long header, Initial type
    // Reserved version 0x0a0a0a0a (grease pattern, never assigned).
    repeat(4) { packet[i++] = 0x0A }
    packet[i++] = dcid.size.toByte()
    dcid.copyInto(packet, i); i += dcid.size
    packet[i++] = scid.size.toByte()
    scid.copyInto(packet, i); i += scid.size
    // Token length 0, then a length varint covering the padding.
    packet[i++] = 0
    val payloadLength = packet.size - i - 2
    packet[i++] = (0x40 or (payloadLength shr 8)).toByte()
    packet[i++] = (payloadLength and 0xFF).toByte()
    // Remaining bytes stay zero padding.
    return packet
}

/** True when [data] is a QUIC Version Negotiation reply to our probe. */
internal fun isVersionNegotiation(
    data: ByteArray,
    length: Int,
    dcid: ByteArray,
    scid: ByteArray,
): Boolean {
    // Long header form bit set, version field zero = VN packet.
    if (length < 7) return false
    if (data[0].toInt() and 0x80 == 0) return false
    if (data[1].toInt() != 0 || data[2].toInt() != 0 ||
        data[3].toInt() != 0 || data[4].toInt() != 0
    ) {
        return false
    }
    var i = 5
    val replyDcidLength = data[i++].toInt() and 0xFF
    if (i + replyDcidLength >= length) return false
    // VN echoes the client's SCID as its DCID, and vice versa.
    if (!data.copyOfRange(i, i + replyDcidLength).contentEquals(scid)) {
        return false
    }
    i += replyDcidLength
    val replyScidLength = data[i++].toInt() and 0xFF
    if (i + replyScidLength > length) return false
    return data.copyOfRange(i, i + replyScidLength).contentEquals(dcid)
}

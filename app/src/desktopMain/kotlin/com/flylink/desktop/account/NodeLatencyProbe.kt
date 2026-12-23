package com.flylink.desktop.account

import com.flylink.desktop.NodeLatency
import com.flylink.desktop.sendWithDirectFallback
import com.flylink.desktop.windowsSystemProxy
import com.flylink.shared.core.account.NodeEndpoint
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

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
 * Production probes first try the physical interface, bypassing
 * TUN/proxy routing + fake-IP DNS (see PhysicalDirectProbe).
 * Yi 2026-12-23 v0.1.2: every usable VLESS node still reported
 * Failed direct while HY2/TUIC answered in seconds — on his
 * network the direct TCP path to node ports is blackholed even
 * though the nodes work through the system route. A failed
 * direct attempt therefore falls back to a plain system-route
 * handshake to the same resolved public address; the reported
 * ms is that real handshake, never an estimate.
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
                return NodeLatency.Failed
            }
            if (addresses.isEmpty()) return NodeLatency.Failed
            return if (endpoint.protocol.lowercase() in UDP_PROTOCOLS) {
                probeQuic(addresses, endpoint.port, started)
            } else {
                probeTcp(addresses, endpoint.port, started)
            }
        }
        // Production: resolve + probe bound to the physical
        // interface, bypassing TUN/proxy routing and fake-IP
        // DNS (PhysicalDirectProbe). No physical interface or a
        // failed bind is an honest failure, never a tunnel
        // measurement dressed up as direct latency.
        // DNS gets its own budget and does not count toward
        // the handshake latency: sharing one 5s budget let a
        // slow direct-DNS walk consume everything and every
        // node reported timeout without a handshake attempt
        // (Yi 2026-12-22).
        var addresses = PhysicalDirect.resolve(
            endpoint.server,
            DNS_BUDGET_MS,
        ).filter { isPublicUnicast(it) }
        if (addresses.isEmpty()) {
            // DNS fallback (Yi 2026-12-23): direct UDP/53 can be
            // blocked by Kill Switch WFP while connected, and the
            // system resolver answers fake-IP — resolve via DoH
            // over the system route so usable nodes still probe.
            addresses = resolveViaDoh(endpoint.server)
                .filter { isPublicUnicast(it) }
        }
        if (addresses.isEmpty()) return NodeLatency.Failed
        addresses = addresses.sortedBy { it is java.net.Inet6Address }
        val handshakeStarted = System.nanoTime()
        val udp = endpoint.protocol.lowercase() in UDP_PROTOCOLS
        var sawTimeout = false
        // Cap the direct attempt so a blackholed direct path
        // still leaves budget for the system-route fallback.
        val directBudgetMs = minOf(timeoutMs.toLong(), DIRECT_BUDGET_MS)
        for (address in addresses) {
            val remaining = directBudgetMs - elapsedMs(handshakeStarted)
            if (remaining <= 0) break
            val outcome = if (udp) {
                val dcid = ByteArray(8).also { SecureRandom().nextBytes(it) }
                val scid = ByteArray(8).also { SecureRandom().nextBytes(it) }
                PhysicalDirect.udpExchange(
                    address, endpoint.port,
                    quicVersionProbePacket(dcid, scid),
                    remaining.toInt().coerceAtLeast(1),
                ) { data, len -> isVersionNegotiation(data, len, dcid, scid) }
            } else {
                PhysicalDirect.tcp(
                    address, endpoint.port,
                    remaining.toInt().coerceAtLeast(1),
                )
            }
            when (outcome) {
                DirectOutcome.OK ->
                    return NodeLatency.Ok(elapsedMs(handshakeStarted).coerceAtLeast(1))
                DirectOutcome.TIMEOUT -> sawTimeout = true
                DirectOutcome.REFUSED, DirectOutcome.FAILED -> Unit
            }
        }
        // Direct path failed for every address: fall back to the
        // system route (plain socket, same public addresses).
        // Latency reported is the fallback handshake alone.
        val fallbackStarted = System.nanoTime()
        var fallback = if (udp) {
            probeQuic(addresses, endpoint.port, fallbackStarted)
        } else {
            probeTcp(addresses, endpoint.port, fallbackStarted)
        }
        if (!udp && fallback !is NodeLatency.Ok) {
            // Retry by hostname through the system resolver/route:
            // third-party nodes that refuse resolved-address probes
            // still answer the route Clash itself uses.
            fallback = probeTcpHost(endpoint.server, endpoint.port)
        }
        if (!udp && fallback !is NodeLatency.Ok) {
            // System-proxy CONNECT (Yi 2026-12-23): third-party
            // nodes timed out direct while self nodes answered;
            // in Clash system-proxy mode a plain socket bypasses
            // the proxy entirely. CONNECT through it measures the
            // real proxy->node TCP handshake.
            fallback = probeTcpViaSystemProxy(endpoint.server, endpoint.port)
        }
        if (fallback is NodeLatency.Ok) return fallback
        return if (sawTimeout || fallback == NodeLatency.Timeout) {
            NodeLatency.Timeout
        } else {
            NodeLatency.Failed
        }
    }

    private fun probeTcp(
        addresses: List<InetAddress>,
        port: Int,
        started: Long,
    ): NodeLatency {
        var sawTimeout = false
        for (address in addresses) {
            val remaining = timeoutMs - elapsedMs(started)
            if (remaining <= 0) return NodeLatency.Timeout
            try {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(address, port),
                        minOf(remaining, 2_000L).toInt().coerceAtLeast(1),
                    )
                }
                return NodeLatency.Ok(elapsedMs(started).coerceAtLeast(1))
            } catch (e: SocketTimeoutException) {
                sawTimeout = true
            } catch (e: ConnectException) {
                // Refused on this address; another may answer.
            } catch (e: Exception) {
                // Unreachable etc.; try the next address.
            }
        }
        return if (sawTimeout) NodeLatency.Timeout else NodeLatency.Failed
    }

    private fun probeTcpHost(host: String, port: Int): NodeLatency {
        val started = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), 2_500) }
            val ms = elapsedMs(started)
            // <3ms means a local TUN/proxy answered, not the node:
            // reporting it would be a fake 1ms (Yi 2026-12-23).
            if (ms < 3) NodeLatency.Failed else NodeLatency.Ok(ms)
        } catch (e: SocketTimeoutException) {
            NodeLatency.Timeout
        } catch (e: Exception) {
            NodeLatency.Failed
        }
    }

    private fun probeTcpViaSystemProxy(host: String, port: Int): NodeLatency {
        val proxy = windowsSystemProxy() ?: return NodeLatency.Failed
        val proxyAddr = proxy.address() as? InetSocketAddress
            ?: return NodeLatency.Failed
        val started = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(proxyAddr, 3_000)
                socket.soTimeout = 4_000
                val out = socket.getOutputStream()
                out.write(
                    "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                val head = ByteArray(256)
                var read = 0
                while (read < head.size) {
                    val n = socket.getInputStream()
                        .read(head, read, head.size - read)
                    if (n < 0) break
                    read += n
                    if (String(head, 0, read, Charsets.US_ASCII)
                            .contains("\r\n\r\n")
                    ) break
                }
                val status = String(head, 0, read, Charsets.US_ASCII)
                if (!status.contains(" 200")) return NodeLatency.Failed
                val ms = elapsedMs(started)
                if (ms < 3) NodeLatency.Failed else NodeLatency.Ok(ms)
            }
        } catch (e: SocketTimeoutException) {
            NodeLatency.Timeout
        } catch (e: Exception) {
            NodeLatency.Failed
        }
    }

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
            if (remaining <= 0) return NodeLatency.Timeout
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
                return NodeLatency.Failed
            }
        }
        return NodeLatency.Timeout
    }

    private fun resolveViaDoh(host: String): List<InetAddress> = try {
        val client = java.net.http.HttpClient.newBuilder()
            .proxy(com.flylink.desktop.systemProxySelector())
            .connectTimeout(java.time.Duration.ofSeconds(3))
            .build()
        val request = java.net.http.HttpRequest.newBuilder(
            java.net.URI.create(
                "https://1.1.1.1/dns-query?name=" +
                    java.net.URLEncoder.encode(host, "UTF-8") +
                    "&type=A",
            ),
        ).header("accept", "application/dns-json")
            .timeout(java.time.Duration.ofSeconds(4))
            .GET().build()
        val body = client.sendWithDirectFallback(
            request,
            java.net.http.HttpResponse.BodyHandlers.ofString(),
        ).body()
        Regex("\"data\"\\s*:\\s*\"(\\d{1,3}(?:\\.\\d{1,3}){3})\"")
            .findAll(body)
            .mapNotNull {
                runCatching { InetAddress.getByName(it.groupValues[1]) }
                    .getOrNull()
            }
            .distinct().toList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun elapsedMs(started: Long): Long =
        (System.nanoTime() - started) / 1_000_000

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val DNS_BUDGET_MS = 2_500L
        const val DIRECT_BUDGET_MS = 1_200L
        private val UDP_PROTOCOLS = setOf("hysteria2", "hy2", "tuic")
    }
}

private fun InetAddress.isPublicAddress(): Boolean =
    !isLoopbackAddress && !isSiteLocalAddress && !isLinkLocalAddress &&
        !isMulticastAddress && !isAnyLocalAddress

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

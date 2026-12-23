package com.flylink.desktop.account

import com.flylink.desktop.LatencyFailReason
import com.flylink.desktop.NodeLatency
import com.flylink.desktop.sendWithDirectFallback
import com.flylink.desktop.windowsSystemProxyEndpoint
import com.flylink.shared.core.account.NodeEndpoint
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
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
 * Production races every real path in parallel (the v0.1.12
 * shape Yi measured all-normal): physical-interface-bound
 * direct (bypasses TUN/proxy, see PhysicalDirectProbe), plain
 * system-route socket to the resolved address, system-route
 * by hostname, and CONNECT/SOCKS through the Windows system
 * proxy. First genuine handshake wins; the reported ms is
 * that attempt's own elapsed, never an estimate.
 *
 * v0.1.13 deleted every path but the bound one and v0.1.14
 * kept a sequential bound->ordinary chain; Yi measured
 * every node failing on both (VLESS 不可达, hy2/tuic 超时).
 * The v0.1.14 ordinary fallback could not rescue it: DNS was
 * bound-UDP first with DoH only when empty, so a poisoned-
 * but-public UDP/53 answer (routine on Yi's network) was
 * dialed by every path and DoH never ran; and with the
 * tunnel connected + Kill Switch on, WFP blocks GUI physical
 * egress to any non-current node (block-all) and outside
 * DNS, permits only TUN-routed traffic, the endpoint /32
 * and loopback — so the bound/ordinary direct paths are
 * blocked by construction and the only live routes are the
 * TUN itself and the loopback system proxy, the path
 * v0.1.13/14 had deleted. v0.1.15 restores the v0.1.12
 * multi-path race: the bound path is one racer among many
 * (true adapter index kept), never a gatekeeper, and DNS
 * merges direct + multi-provider DoH in parallel with DoH
 * answers first. While a TUN is active, an ordinary-route
 * answer in <3ms is the local stack answering, not the
 * node: it is rejected inside the race (LOCAL_ANSWER) and
 * the race keeps waiting for a real path — connected nodes
 * show a real round trip, never a fake 1ms.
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
        // Production (v0.1.15, restoring the v0.1.12 race Yi
        // measured all-normal): every real path races in
        // parallel from t=0 and the first genuine handshake
        // wins; the reported ms is that attempt's own elapsed:
        //   1. physical-interface-bound direct (bypasses TUN)
        //   2. plain system-route socket to the resolved IP
        //   3. system-route by hostname (resolver's answer)
        //   4. CONNECT/SOCKS through the Windows system proxy
        // The bound path is one racer, never a gatekeeper:
        // v0.1.14 ran it as a sequential first stage and its
        // ordinary fallback dialed the same possibly-poisoned
        // DNS answer, while connected+KillSwitch WFP blocks
        // GUI physical egress outright — only TUN-routed and
        // loopback-proxy routes stay live there. DNS merges
        // direct-UDP and multi-provider DoH in parallel, DoH
        // answers first, so one poisoned source cannot sink
        // the probe (see resolveMerged).
        if (isNonPublicLiteral(endpoint.server)) {
            // LAN-scan guard: a non-public literal is never
            // probed on any path, hostname/proxy included.
            return NodeLatency.Failed(
                LatencyFailReason.NO_DIRECT_PATH,
            )
        }
        val tunnelActive = PhysicalDirect.tunnelActive()
        val addresses = resolveMerged(endpoint.server)
            .filter { isPublicUnicast(it) }
            .sortedBy { it is java.net.Inet6Address }
            .take(6)
        val udp = endpoint.protocol.lowercase() in UDP_PROTOCOLS
        val attempts = mutableListOf<Callable<NodeLatency>>()
        for (address in addresses) {
            // Path 1: bound physical direct. Bound-only: the
            // ordinary routes race beside it below instead of
            // waiting behind a sequential bound stage.
            attempts += Callable {
                val result = if (udp) {
                    val dcid = ByteArray(8).also {
                        SecureRandom().nextBytes(it)
                    }
                    val scid = ByteArray(8).also {
                        SecureRandom().nextBytes(it)
                    }
                    PhysicalDirect.udpExchange(
                        address, endpoint.port,
                        quicVersionProbePacket(dcid, scid),
                        ATTEMPT_BUDGET_MS, tunnelActive,
                        boundOnly = true,
                    ) { data, len ->
                        isVersionNegotiation(data, len, dcid, scid)
                    }
                } else {
                    PhysicalDirect.tcp(
                        address, endpoint.port, ATTEMPT_BUDGET_MS,
                        tunnelActive, boundOnly = true,
                    )
                }
                when (result.outcome) {
                    DirectOutcome.OK -> NodeLatency.Ok(
                        result.elapsedMs.coerceAtLeast(1),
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
                    DirectOutcome.LOCAL_ANSWER -> NodeLatency.Failed(
                        LatencyFailReason.LOCAL_ANSWER,
                    )
                    DirectOutcome.FAILED -> NodeLatency.Failed(
                        LatencyFailReason.UNREACHABLE,
                    )
                }
            }
            // Path 2: plain system-route socket to the same
            // resolved IP. While a TUN is up, a <3ms answer
            // is the local stack, rejected inside the race so
            // a real path can still win (never fake 1ms).
            attempts += Callable {
                val startedAt = System.nanoTime()
                val result = if (udp) {
                    probeQuic(listOf(address), endpoint.port, startedAt)
                } else {
                    probeTcp(listOf(address), endpoint.port, startedAt)
                }
                rejectLocalAnswer(result, tunnelActive)
            }
        }
        if (udp) {
            // Path 3 (UDP): system-resolver hostname QUIC —
            // the only route left when every DNS source above
            // failed but the system/TUN resolver still answers
            // (fake-IP UDP is relayed by the TUN to the node;
            // the VN reply must echo our connection IDs).
            attempts += Callable {
                rejectLocalAnswer(
                    probeQuicHost(endpoint.server, endpoint.port),
                    tunnelActive,
                )
            }
        } else {
            // Path 3: system-route by hostname.
            attempts += Callable {
                probeTcpHost(endpoint.server, endpoint.port)
            }
            // Path 4: system proxy CONNECT/SOCKS. Loopback
            // proxy traffic is permitted even under the Kill
            // Switch, so this is a live route when connected.
            attempts += Callable {
                probeTcpViaSystemProxy(endpoint.server, endpoint.port)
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
                    LatencyFailReason.PROXY -> 3
                    LatencyFailReason.NO_DIRECT_PATH -> 2
                    LatencyFailReason.LOCAL_ANSWER -> 2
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

    /**
     * Direct-UDP DNS and several DoH providers raced truly in
     * parallel (public only), DoH answers first.
     *
     * Yi 2026-12-23 root cause, third-party all-超时: the old
     * merge waited on the direct-UDP future first (up to its
     * full 2.5s budget when UDP/53 is blackholed/poisoned) and
     * only then gave DoH the leftover ~0.5s — a TLS handshake
     * to 1.1.1.1 through TUN/system-proxy rarely fits, so the
     * one trustworthy answer was discarded and every path
     * dialed poisoned or no addresses. 1.1.1.1 DoH alone is
     * also frequently blocked; AliDNS/DNSPod DoH stay reachable
     * domestically, and through the connected TUN the foreign
     * providers work too. Whichever answers, DoH outranks
     * direct-UDP because direct answers are the poisoned ones.
     */
    private fun resolveMerged(host: String): List<InetAddress> {
        literalPublic(host)?.let { return listOf(it) }
        val now = System.currentTimeMillis()
        mergedDnsCache[host]?.let {
            if (it.first > now) return it.second
        }
        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "flink-latency-dns").apply { isDaemon = true }
        }
        try {
            val direct = pool.submit(Callable {
                // One DNS source among many, raced in parallel:
                // bound direct UDP + literal-IP DoH. Its answer
                // may be poisoned-but-public, so it never gates
                // the DoH providers below (the v0.1.14 bug).
                when (
                    val r = PhysicalDirect.resolveDirect(
                        host, DNS_BUDGET_MS,
                    )
                ) {
                    is DirectResolveResult.Addresses -> r.addresses
                    else -> emptyList()
                }
            })
            val dohFutures = DOH_PROVIDERS.map { provider ->
                pool.submit(Callable { resolveViaDoh(host, provider) })
            }
            val startedAt = System.nanoTime()
            val deadline = startedAt + RESOLVE_BUDGET_MS * 1_000_000L
            val dohFound = LinkedHashSet<InetAddress>()
            var directFound: List<InetAddress> = emptyList()
            var directDone = false
            while (System.nanoTime() < deadline) {
                for (f in dohFutures) {
                    if (f.isDone) {
                        runCatching { dohFound += f.get() }
                    }
                }
                if (!directDone && direct.isDone) {
                    directDone = true
                    directFound = runCatching { direct.get() }
                        .getOrDefault(emptyList())
                }
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                val dohDone = dohFutures.all { it.isDone }
                // Enough: a DoH answer plus a short grace for a
                // second provider, or everything finished.
                if (dohFound.isNotEmpty() && elapsed >= 1_200) break
                if (dohDone && directDone) break
                if (dohDone && dohFound.isEmpty() && directDone) break
                Thread.sleep(10)
            }
            // Final harvest of anything that landed at the wire.
            for (f in dohFutures) {
                if (f.isDone) runCatching { dohFound += f.get() }
            }
            if (direct.isDone) {
                directFound = runCatching { direct.get() }
                    .getOrDefault(emptyList())
            }
            val merged = (dohFound + directFound).distinct()
            if (merged.isNotEmpty()) {
                mergedDnsCache[host] =
                    (now + 5 * 60_000) to merged
            }
            return merged
        } finally {
            pool.shutdownNow()
        }
    }

    private fun literalPublic(host: String): InetAddress? {
        val h = host.trim().removeSurrounding("[", "]")
        val isV4 = h.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val isV6 = h.contains(':') &&
            h.all { it.isDigit() || it in "abcdefABCDEF:." }
        if (!isV4 && !isV6) return null
        return runCatching { InetAddress.getByName(h) }.getOrNull()
            ?.takeIf { isPublicUnicast(it) }
    }

    /** True when [host] is an IP literal that is not public
     *  unicast: never probed on any path (LAN-scan guard). */
    private fun isNonPublicLiteral(host: String): Boolean {
        val h = host.trim().removeSurrounding("[", "]")
        val isV4 = h.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val isV6 = h.contains(':') &&
            h.all { it.isDigit() || it in "abcdefABCDEF:." }
        if (!isV4 && !isV6) return false
        val addr = runCatching { InetAddress.getByName(h) }
            .getOrNull() ?: return true
        return !isPublicUnicast(addr)
    }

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

    private fun probeTcpHost(host: String, port: Int): NodeLatency {
        val started = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), 5_000) }
            val ms = elapsedMs(started)
            // <3ms means a local TUN/proxy answered, not the node:
            // reporting it would be a fake 1ms (Yi 2026-12-23).
            if (ms < 3) {
                NodeLatency.Failed(LatencyFailReason.LOCAL_ANSWER)
            } else {
                NodeLatency.Ok(ms)
            }
        } catch (e: UnknownHostException) {
            NodeLatency.Failed(LatencyFailReason.DNS)
        } catch (e: SocketTimeoutException) {
            NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
        } catch (e: ConnectException) {
            NodeLatency.Failed(LatencyFailReason.REFUSED)
        } catch (e: Exception) {
            NodeLatency.Failed(LatencyFailReason.UNREACHABLE)
        }
    }

    /**
     * CONNECT (HTTP proxy) or SOCKS5 CONNECT through the Windows
     * system proxy. Yi 2026-12-23: this fallback never fired for
     * a `socks=127.0.0.1:…` system-proxy entry (v2rayN-style) —
     * the parser only recognised http/https entries and handed
     * the raw "socks=…" string to the host parser, which failed,
     * so the one path that resolves+dials third-party hosts
     * through the user's existing proxy silently did nothing.
     */
    private fun probeTcpViaSystemProxy(host: String, port: Int): NodeLatency {
        val endpoint = windowsSystemProxyEndpoint()
            ?: return NodeLatency.Failed(LatencyFailReason.PROXY)
        val started = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(endpoint.host, endpoint.port), 3_000,
                )
                socket.soTimeout = 6_000
                val ok = if (endpoint.socks) {
                    socks5Connect(socket, host, port)
                } else {
                    httpConnect(socket, host, port)
                }
                if (!ok) {
                    return NodeLatency.Failed(LatencyFailReason.PROXY)
                }
                val ms = elapsedMs(started)
                if (ms < 3) {
                    NodeLatency.Failed(LatencyFailReason.LOCAL_ANSWER)
                } else {
                    NodeLatency.Ok(ms)
                }
            }
        } catch (e: SocketTimeoutException) {
            NodeLatency.Timeout(LatencyFailReason.PROXY)
        } catch (e: Exception) {
            NodeLatency.Failed(LatencyFailReason.PROXY)
        }
    }

    private fun httpConnect(socket: Socket, host: String, port: Int): Boolean {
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
        return String(head, 0, read, Charsets.US_ASCII).contains(" 200")
    }

    /** SOCKS5 no-auth CONNECT by domain name (proxy resolves). */
    private fun socks5Connect(socket: Socket, host: String, port: Int): Boolean {
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val greeting = ByteArray(2)
        if (!readFully(input, greeting)) return false
        if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
            return false
        }
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        if (hostBytes.isEmpty() || hostBytes.size > 255) return false
        out.write(
            byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()) +
                hostBytes +
                byteArrayOf((port shr 8).toByte(), port.toByte()),
        )
        out.flush()
        val head = ByteArray(4)
        if (!readFully(input, head)) return false
        if (head[0] != 0x05.toByte() || head[1] != 0x00.toByte()) {
            return false
        }
        val addrLen = when (head[3].toInt()) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> {
                val lenByte = ByteArray(1)
                if (!readFully(input, lenByte)) return false
                lenByte[0].toInt() and 0xFF
            }
            else -> return false
        }
        return readFully(input, ByteArray(addrLen + 2))
    }

    private fun readFully(
        input: java.io.InputStream,
        buffer: ByteArray,
    ): Boolean {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) return false
            read += n
        }
        return true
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

    /**
     * QUIC VN probe by hostname through the system resolver
     * (v0.1.15). DatagramSocket.connect(SocketAddress) resolves
     * the name itself; a TUN fake-IP answer is relayed by the
     * tunnel to the real node and the VN reply must echo our
     * connection IDs, so a local synthetic answer cannot fake
     * it. <3ms under a TUN is still rejected by the caller.
     */
    private fun probeQuicHost(host: String, port: Int): NodeLatency {
        val started = System.nanoTime()
        val dcid = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val scid = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val packet = quicVersionProbePacket(dcid, scid)
        return try {
            DatagramSocket().use { socket ->
                socket.connect(InetSocketAddress(host, port))
                val buffer = ByteArray(2048)
                val deadline = System.nanoTime() +
                    ATTEMPT_BUDGET_MS * 1_000_000L
                while (System.nanoTime() < deadline) {
                    socket.send(DatagramPacket(packet, packet.size))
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
                    if (isVersionNegotiation(
                            reply.data, reply.length, dcid, scid,
                        )
                    ) {
                        return NodeLatency.Ok(
                            elapsedMs(started).coerceAtLeast(1),
                        )
                    }
                }
                NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
            }
        } catch (e: UnknownHostException) {
            NodeLatency.Failed(LatencyFailReason.DNS)
        } catch (e: SocketTimeoutException) {
            NodeLatency.Timeout(LatencyFailReason.NO_ANSWER)
        } catch (e: Exception) {
            NodeLatency.Failed(LatencyFailReason.UNREACHABLE)
        }
    }

    private fun resolveViaDoh(host: String, provider: String): List<InetAddress> = try {
        val client = java.net.http.HttpClient.newBuilder()
            .proxy(com.flylink.desktop.systemProxySelector())
            .connectTimeout(java.time.Duration.ofSeconds(2))
            .build()
        val request = java.net.http.HttpRequest.newBuilder(
            java.net.URI.create(
                provider + "?name=" +
                    java.net.URLEncoder.encode(host, "UTF-8") +
                    "&type=A",
            ),
        ).header("accept", "application/dns-json")
            .timeout(java.time.Duration.ofSeconds(3))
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
        const val DEFAULT_TIMEOUT_MS = 6_000
        const val DNS_BUDGET_MS = 2_500L
        const val RESOLVE_BUDGET_MS = 4_000L
        const val ATTEMPT_BUDGET_MS = 5_000
        const val RACE_BUDGET_MS = 7_000L
        private val UDP_PROTOCOLS = setOf("hysteria2", "hy2", "tuic")
        private val DOH_PROVIDERS = listOf(
            "https://1.1.1.1/dns-query",
            "https://8.8.8.8/dns-query",
            "https://dns.alidns.com/dns-query",
            "https://doh.pub/dns-query",
        )
        private val mergedDnsCache =
            java.util.concurrent.ConcurrentHashMap<
                String, Pair<Long, List<InetAddress>>>()
    }
}


/**
 * Ordinary-route <3ms answer while a TUN is active is the
 * local tunnel stack answering, not the node (fake 1ms).
 * Reject it inside the race so the race keeps waiting for a
 * real path; with no TUN up, or a real round trip, the
 * number stands. Bound-path and proxy results are not
 * passed through here (bound bypasses the TUN; proxy and
 * hostname paths carry their own <3ms rejection).
 */
internal fun rejectLocalAnswer(
    result: NodeLatency,
    tunnelActive: Boolean,
): NodeLatency =
    if (result is NodeLatency.Ok &&
        !acceptOrdinaryResult(result.ms, tunnelActive)
    ) {
        NodeLatency.Failed(LatencyFailReason.LOCAL_ANSWER)
    } else {
        result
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

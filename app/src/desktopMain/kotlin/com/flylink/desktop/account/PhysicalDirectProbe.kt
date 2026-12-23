package com.flylink.desktop.account

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/**
 * Direct-to-node probing that bypasses any TUN / proxy routing
 * (Yi 2026-12-22). The raw sockets in NodeLatencyProbe never read
 * proxy environment variables, but a TUN interface
 * (Clash / FlyLink itself) captures packets at the routing layer,
 * so an unbound probe measures local -> current tunnel -> node.
 *
 * Fix: pick the physical interface (Ethernet / Wi-Fi, never a
 * TUN/virtual adapter), bind the probe socket to it, and on
 * Windows also set IP_UNICAST_IF / IPV6_UNICAST_IF via Winsock
 * so the egress interface is forced even when the TUN owns the
 * default route. Linux/macOS use SO_BINDTODEVICE / IP_BOUND_IF
 * when the JDK exposes them, plus the source-address bind.
 *
 * DNS is resolved with a direct UDP query bound the same way,
 * so a TUN fake-IP resolver cannot hand back a synthetic
 * address; fake-IP / non-public answers are rejected outright.
 * Yi 2026-12-23 v0.1.13 made the bound path the ONLY path and
 * every node failed (VLESS 不可达, hy2/tuic 超时): on Windows
 * the JDK's NetworkInterface.index is the adapter's
 * Ipv6IfIndex, NOT its IPv4 IfIndex (OpenJDK
 * NetworkInterface_winXP.c maps index = Ipv6IfIndex), so
 * IP_UNICAST_IF forced egress onto a wrong/nonexistent IPv4
 * interface — setsockopt/bind succeeded, connect then failed
 * unreachable and UDP blackholed. v0.1.14 fixes the index at
 * the source (GetAdaptersAddresses matched by source IP:
 * IfIndex for IPv4, Ipv6IfIndex for IPv6, read back after
 * setsockopt) AND restores an ordinary-direct fallback:
 * bound path first; if it cannot bind/force or is
 * unreachable/times out, an unbound (or source-bound-only)
 * socket dials the target IP directly — never a system
 * proxy. While a TUN is active an ordinary answer faster
 * than 3ms is a local TUN answer, not the node, and is
 * rejected as LOCAL_ANSWER instead of shown as fake ms.
 * DNS: bound direct UDP first, then DoH to a literal
 * resolver IP with Proxy.NO_PROXY (encrypted, so no fake-IP;
 * never the system proxy / system resolver).
 * v0.1.15: Yi still measured every node failing on v0.1.14.
 * The sequential bound->ordinary chain could not rescue it:
 * a poisoned-but-public bound-UDP DNS answer meant DoH
 * never ran and every path dialed the poisoned IP, and
 * connected+KillSwitch WFP blocks GUI physical egress to
 * non-current nodes outright (only TUN-routed and loopback
 * proxy routes live). NodeLatencyProbe therefore races
 * this bound path as ONE path among the restored v0.1.12
 * system-route / hostname / system-proxy paths (boundOnly),
 * and resolveDirect is one parallel DNS source among
 * multi-provider DoH, never the gatekeeper.
 * Endpoints and hostnames are never logged or persisted.
 */

internal enum class DirectOutcome {
    OK, REFUSED, TIMEOUT, FAILED,

    /** No physical interface could be bound + egress-forced
     *  and the ordinary-direct fallback could not run either. */
    NO_DIRECT_PATH,

    /** Ordinary-direct fallback answered in <3ms while a TUN
     *  is active: the local tunnel stack answered, not the
     *  node. Rejected, never shown as ms (v0.1.14). */
    LOCAL_ANSWER,
}

/** Outcome plus the winning attempt's OWN elapsed time, so a
 *  fallback after a blackholed bound stage reports the real
 *  round trip, not bound-stage wait + round trip. */
internal data class DirectResult(
    val outcome: DirectOutcome,
    val elapsedMs: Long,
)

/** How one probe socket is attached to the network. */
internal enum class BindMode {
    /** Egress-forced onto the physical interface + source
     *  bound. Preferred: cannot ride a TUN. */
    FORCED,

    /** Source-bound to the physical address only (the
     *  pre-v0.1.13 Windows mode that measured real values). */
    SOURCE_ONLY,

    /** Plain unbound socket to the target IP. No proxy is
     *  ever consulted; routing is the OS default. */
    UNBOUND,
}

/** A remote node cannot answer in under 3ms through any real
 *  path while a TUN owns routing — that is the local stack.
 *  Ordinary-direct results are accepted only when no TUN is
 *  active, or the answer took at least this long. */
internal const val LOCAL_ANSWER_THRESHOLD_MS = 3L

internal fun acceptOrdinaryResult(
    elapsedMs: Long,
    tunnelActive: Boolean,
): Boolean = !tunnelActive || elapsedMs >= LOCAL_ANSWER_THRESHOLD_MS

/** IP_UNICAST_IF option bytes: IPv4 index in network byte
 *  order, IPv6 index in host byte order (MSDN). The byte
 *  order was never the v0.1.13 bug — the index value was. */
internal fun unicastIfOptionBytes(index: Int, ipv6: Boolean): ByteArray =
    if (ipv6) {
        byteArrayOf(
            index.toByte(), (index shr 8).toByte(),
            (index shr 16).toByte(), (index shr 24).toByte(),
        )
    } else {
        byteArrayOf(
            (index shr 24).toByte(), (index shr 16).toByte(),
            (index shr 8).toByte(), index.toByte(),
        )
    }

/** One direct UDP exchange: a reply, silence, or no bound
 *  direct path at all (bind/force failure is not silence). */
internal sealed interface UdpDirectResult {
    data class Reply(val bytes: ByteArray) : UdpDirectResult
    data object NoAnswer : UdpDirectResult
    data object NoDirectPath : UdpDirectResult
}

/** Direct DNS outcome: addresses, honest DNS failure, or no
 *  bound direct path to ask through. */
internal sealed interface DirectResolveResult {
    data class Addresses(val addresses: List<InetAddress>) :
        DirectResolveResult
    data object DnsFailed : DirectResolveResult
    data object NoDirectPath : DirectResolveResult
}

internal data class InterfaceCandidate(
    val index: Int,
    val name: String,
    val displayName: String,
    val isVirtual: Boolean,
    val isLoopback: Boolean,
    val isUp: Boolean,
    val supportsMulticast: Boolean,
    val mtu: Int,
    val addresses: List<InetAddress>,
)

internal data class PhysicalInterface(
    val index: Int,
    val name: String,
    val ipv4: Inet4Address?,
    val ipv6: Inet6Address?,
) {
    fun localFor(target: InetAddress): InetAddress? =
        if (target is Inet6Address) ipv6 ?: ipv4 else ipv4 ?: ipv6
}

private val TUN_KEYWORDS = listOf(
    "tun", "tap", "wintun", "wireguard", "clash", "mihomo", "meta",
    "tailscale", "zerotier", "openvpn", "vpn", "flylink", "virtual",
    "vmware", "virtualbox", "hyper-v", "vethernet", "docker",
    "loopback", "pseudo", "teredo", "isatap", "6to4", "bluetooth",
    "utun", "ppp", "wg-", "sing-box", "singbox",
)

/** Pure selection so tests can pin the TUN exclusion. */
internal fun selectPhysicalInterface(
    candidates: List<InterfaceCandidate>,
): PhysicalInterface? = selectPhysicalInterfaces(candidates).firstOrNull()

/** All physical candidates, best first. Racing more than the
 *  top pick matters: a machine with Ethernet + Wi-Fi (or a
 *  dock) can rank an interface with no working gateway first,
 *  and binding every probe to it blackholes all of them
 *  (Yi 2026-12-22: every node timed out). */
internal fun selectPhysicalInterfaces(
    candidates: List<InterfaceCandidate>,
): List<PhysicalInterface> {
    val scored = candidates.mapNotNull { c ->
        if (!c.isUp || c.isLoopback || c.isVirtual) return@mapNotNull null
        val label = (c.name + " " + c.displayName).lowercase()
        if (TUN_KEYWORDS.any { it in label }) return@mapNotNull null
        val ipv4 = c.addresses.filterIsInstance<Inet4Address>()
            .firstOrNull { it.isUsableLocal() }
        val ipv6 = c.addresses.filterIsInstance<Inet6Address>()
            .firstOrNull { it.isUsableLocal() }
        if (ipv4 == null && ipv6 == null) return@mapNotNull null
        var score = 0
        if (ipv4 != null) score += 20
        if (c.supportsMulticast) score += 10
        if (c.mtu >= 1400) score += 10
        if (
            listOf("ethernet", "wi-fi", "wifi", "wlan", "以太网", "无线")
                .any { it in label }
        ) {
            score += 50
        }
        if (Regex("^(en|eth|wlan|wl)\\d").containsMatchIn(c.name.lowercase())) {
            score += 20
        }
        Triple(score, c, PhysicalInterface(c.index, c.name, ipv4, ipv6))
    }
    return scored.sortedByDescending { it.first }.map { it.third }
}

private fun InetAddress.isUsableLocal(): Boolean =
    !isLoopbackAddress && !isLinkLocalAddress && !isMulticastAddress &&
        !isAnyLocalAddress

internal fun currentPhysicalInterface(): PhysicalInterface? =
    currentPhysicalInterfaces().firstOrNull()

internal fun currentInterfaceCandidates(): List<InterfaceCandidate> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .map { ni ->
            InterfaceCandidate(
                index = ni.index,
                name = ni.name ?: "",
                displayName = ni.displayName ?: "",
                isVirtual = runCatching { ni.isVirtual }.getOrDefault(false),
                isLoopback = runCatching { ni.isLoopback }.getOrDefault(false),
                isUp = runCatching { ni.isUp }.getOrDefault(false),
                supportsMulticast = runCatching { ni.supportsMulticast() }
                    .getOrDefault(false),
                mtu = runCatching { ni.mtu }.getOrDefault(0),
                addresses = ni.inetAddresses.toList(),
            )
        }
} catch (e: Exception) {
    emptyList()
}

internal fun currentPhysicalInterfaces(): List<PhysicalInterface> =
    selectPhysicalInterfaces(currentInterfaceCandidates())

/** True when a TUN/VPN adapter (ours or a third party's) is
 *  up with an address: ordinary routing may then be captured
 *  and a <3ms answer is the local stack, not the node.
 *  Pure over candidates so tests can pin it. */
internal fun hasActiveTunnel(
    candidates: List<InterfaceCandidate>,
): Boolean = candidates.any { c ->
    if (!c.isUp || c.isLoopback) return@any false
    if (c.addresses.none { !it.isLoopbackAddress }) return@any false
    val label = (c.name + " " + c.displayName).lowercase()
    TUN_KEYWORDS.any { it in label }
}

/** Public unicast only; rejects fake-IP (198.18/15), CGNAT,
 *  documentation ranges and every non-routable block so a
 *  TUN resolver answer can never be probed as if real. */
internal fun isPublicUnicast(address: InetAddress): Boolean {
    val b = address.address
    if (address is Inet4Address) {
        val a = b[0].toInt() and 0xFF
        val c = b[1].toInt() and 0xFF
        val d = b[2].toInt() and 0xFF
        return when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && c in 64..127 -> false // CGNAT / Tailscale
            a == 169 && c == 254 -> false
            a == 172 && c in 16..31 -> false
            a == 192 && c == 168 -> false
            a == 192 && c == 0 && d <= 2 -> false
            a == 198 && (c == 18 || c == 19) -> false // fake-IP
            a == 198 && c == 51 && d == 100 -> false
            a == 203 && c == 0 && d == 113 -> false
            a >= 224 -> false
            else -> true
        }
    }
    // IPv6: global unicast 2000::/3 only.
    return (b[0].toInt() and 0xE0) == 0x20
}

internal object PhysicalDirect {
    private val isWindows: Boolean =
        System.getProperty("os.name")?.contains("win", true) == true

    private val racePool = Executors.newCachedThreadPool { r ->
        Thread(r, "flink-latency-probe").apply { isDaemon = true }
    }

    // Resolution cache: 16 concurrent node probes often share a
    // handful of hosts; re-running direct DNS per node floods
    // UDP/53 and every probe pays the full DNS cost.
    private data class CachedDns(val expiresAtMs: Long, val addrs: List<InetAddress>)
    private val dnsCache = ConcurrentHashMap<String, CachedDns>()

    /**
     * Resolve [host] bypassing the system/TUN resolver.
     *
     * All (physical interface x DNS server) A queries race in
     * parallel with a short per-query cap; first public answer
     * wins. The previous sequential walk (3 servers x A+AAAA x
     * 1.2s) could eat the probe's whole 5s budget before a
     * single handshake was attempted, so every node reported
     * timeout (Yi 2026-12-22). [budgetMs] is DNS-only; the
     * caller measures handshake latency after resolution.
     */
    fun resolveDirect(host: String, budgetMs: Long): DirectResolveResult {
        literalAddress(host)?.let {
            // A non-public literal is never probed (LAN-scan
            // guard): no direct path by policy, not a DNS miss.
            return if (isPublicUnicast(it)) {
                DirectResolveResult.Addresses(listOf(it))
            } else {
                DirectResolveResult.NoDirectPath
            }
        }
        val now = System.currentTimeMillis()
        dnsCache[host]?.let {
            if (it.expiresAtMs > now) {
                return DirectResolveResult.Addresses(it.addrs)
            }
        }
        val physicals = currentPhysicalInterfaces().take(3)
        val deadline = System.nanoTime() + budgetMs * 1_000_000
        fun remainingMs(): Long =
            ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
        for (type in listOf(DNS_TYPE_A, DNS_TYPE_AAAA)) {
            if (remainingMs() <= 100) break
            val query = buildDnsQuery(host, type)
                ?: return DirectResolveResult.DnsFailed
            // Stage 1: physical-interface-bound direct UDP.
            var found: List<InetAddress> = emptyList()
            if (physicals.isNotEmpty()) {
                found = boundUdpDns(physicals, query, type, remainingMs())
            }
            // Stage 2 (v0.1.14): bound UDP blackholed (wrong
            // egress, ISP UDP/53 block, …) must not kill every
            // hostname node. DoH to a literal resolver IP with
            // Proxy.NO_PROXY: encrypted answers cannot be
            // TUN fake-IP, and no system proxy/resolver is used.
            if (found.isEmpty() && remainingMs() > 100) {
                found = dohDns(query, type, remainingMs())
            }
            if (found.isNotEmpty()) {
                val distinct = found.distinct()
                dnsCache[host] = CachedDns(now + 5 * 60_000, distinct)
                return DirectResolveResult.Addresses(distinct)
            }
        }
        return DirectResolveResult.DnsFailed
    }

    /** All (physical interface x DNS server) bound UDP queries
     *  race; first public answer wins. Empty on silence or
     *  bind failure — the caller falls back to DoH either way. */
    private fun boundUdpDns(
        physicals: List<PhysicalInterface>,
        query: ByteArray,
        type: Int,
        budgetMs: Long,
    ): List<InetAddress> {
        val perQuery = minOf(900L, budgetMs).toInt()
        if (perQuery <= 0) return emptyList()
        val futures = physicals.flatMap { physical ->
            DNS_SERVERS.map { server ->
                racePool.submit<UdpDirectResult> {
                    udpRequest(
                        physical, server, 53, query, perQuery,
                        mode = BindMode.FORCED,
                    )
                }
            }
        }
        val waitDeadline = System.nanoTime() + perQuery * 1_000_000L
        var found: List<InetAddress> = emptyList()
        var pending = futures.size
        val harvested = BooleanArray(futures.size)
        while (pending > 0 && System.nanoTime() < waitDeadline) {
            for ((i, f) in futures.withIndex()) {
                if (harvested[i] || !f.isDone) continue
                harvested[i] = true
                pending--
                val r = runCatching { f.get() }.getOrNull()
                if (r is UdpDirectResult.Reply) {
                    val answers = parseDnsAnswers(r.bytes, type)
                        .filter { isPublicUnicast(it) }
                    if (answers.isNotEmpty()) found = answers
                }
                if (found.isNotEmpty()) break
            }
            if (found.isNotEmpty()) break
            if (pending > 0) Thread.sleep(10)
        }
        futures.forEach { it.cancel(true) }
        return found
    }

    /** DoH (RFC 8484) POST to literal resolver IPs, raced.
     *  Proxy.NO_PROXY is explicit: the system proxy is never
     *  consulted, and the IP-literal URL needs no DNS itself. */
    private fun dohDns(
        query: ByteArray,
        type: Int,
        budgetMs: Long,
    ): List<InetAddress> {
        val perQuery = minOf(1_500L, budgetMs).toInt()
        if (perQuery <= 0) return emptyList()
        val futures = DOH_ENDPOINTS.map { endpoint ->
            racePool.submit<List<InetAddress>> {
                try {
                    val conn = URL(endpoint)
                        .openConnection(Proxy.NO_PROXY)
                        as HttpsURLConnection
                    conn.requestMethod = "POST"
                    conn.connectTimeout = perQuery
                    conn.readTimeout = perQuery
                    conn.doOutput = true
                    conn.setRequestProperty(
                        "Content-Type", "application/dns-message",
                    )
                    conn.setRequestProperty(
                        "Accept", "application/dns-message",
                    )
                    conn.outputStream.use { it.write(query) }
                    if (conn.responseCode != 200) {
                        emptyList()
                    } else {
                        val body = conn.inputStream.use {
                            it.readBytes()
                        }
                        parseDnsAnswers(body, type)
                            .filter { isPublicUnicast(it) }
                    }
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }
        val waitDeadline = System.nanoTime() + perQuery * 1_000_000L
        var found: List<InetAddress> = emptyList()
        while (System.nanoTime() < waitDeadline) {
            for (f in futures) {
                if (!f.isDone) continue
                val r = runCatching { f.get() }.getOrNull()
                if (!r.isNullOrEmpty()) {
                    found = r
                    break
                }
            }
            if (found.isNotEmpty()) break
            if (futures.all { it.isDone }) break
            Thread.sleep(10)
        }
        futures.forEach { it.cancel(true) }
        return found
    }

    /** Whether a TUN/VPN adapter is currently capturing
     *  ordinary routing (see [hasActiveTunnel]). */
    fun tunnelActive(): Boolean =
        hasActiveTunnel(currentInterfaceCandidates())

    /**
     * TCP handshake latency, bound path first (v0.1.14).
     *
     * Stage 1 races egress-forced + source-bound attempts on
     * every physical candidate. OK and REFUSED are real node
     * answers and return at once. If the bound stage cannot
     * bind/force, is unreachable, or times out — the v0.1.13
     * all-nodes-fail shape — stage 2 dials the target IP with
     * ordinary direct sockets (source-bound-only per physical
     * interface, plus one fully unbound; never a proxy).
     * While a TUN is active, an ordinary answer in <3ms is
     * the local stack and is rejected (LOCAL_ANSWER); a
     * slower ordinary answer, or any ordinary answer with no
     * TUN up, is a real round trip and is accepted.
     */
    fun tcp(
        target: InetAddress,
        port: Int,
        timeoutMs: Int,
        tunnelActive: Boolean,
        boundOnly: Boolean = false,
    ): DirectResult {
        val physicals = currentPhysicalInterfaces().take(3)
        // boundOnly (v0.1.15 race): the bound path gets the
        // full budget as one racer among many; it must never
        // gate or delay the ordinary routes behind a stage.
        val boundBudget = if (boundOnly) {
            timeoutMs
        } else {
            boundStageBudgetMs(timeoutMs)
        }
        val boundAttempts: List<() -> DirectResult> =
            physicals.map { physical ->
                {
                    timed {
                        if (isWindows) {
                            WinsockDirect.tcp(
                                physical, target, port, boundBudget,
                                BindMode.FORCED,
                            )
                        } else {
                            NioDirect.tcp(
                                physical, target, port, boundBudget,
                                BindMode.FORCED,
                            )
                        }
                    }
                }
            }
        val bound = if (boundAttempts.isEmpty()) {
            DirectResult(DirectOutcome.NO_DIRECT_PATH, 0)
        } else {
            raceDirectResults(boundAttempts, boundBudget) { true }
        }
        if (boundOnly ||
            bound.outcome == DirectOutcome.OK ||
            bound.outcome == DirectOutcome.REFUSED
        ) {
            return bound
        }
        val remaining = (timeoutMs - boundBudget).coerceAtLeast(500)
        val ordinaryAttempts: List<() -> DirectResult> =
            physicals.map { physical ->
                {
                    timed {
                        if (isWindows) {
                            WinsockDirect.tcp(
                                physical, target, port, remaining,
                                BindMode.SOURCE_ONLY,
                            )
                        } else {
                            NioDirect.tcp(
                                physical, target, port, remaining,
                                BindMode.SOURCE_ONLY,
                            )
                        }
                    }
                }
            } + listOf {
                timed {
                    if (isWindows) {
                        WinsockDirect.tcp(
                            null, target, port, remaining,
                            BindMode.UNBOUND,
                        )
                    } else {
                        NioDirect.tcp(
                            null, target, port, remaining,
                            BindMode.UNBOUND,
                        )
                    }
                }
            }
        val ordinary = raceDirectResults(
            ordinaryAttempts, remaining,
        ) { acceptOrdinaryResult(it.elapsedMs, tunnelActive) }
        return mergeStageResults(bound, ordinary)
    }

    /** Bound stage gets at most ~1.5s: long enough for any
     *  real node RTT, short enough that a blackholed bound
     *  path still leaves the fallback most of the budget. */
    internal fun boundStageBudgetMs(timeoutMs: Int): Int =
        minOf(1_500, (timeoutMs / 2).coerceAtLeast(250))

    private fun timed(block: () -> DirectOutcome): DirectResult {
        val started = System.nanoTime()
        val outcome = block()
        return DirectResult(
            outcome,
            (System.nanoTime() - started) / 1_000_000,
        )
    }

    /** Prefer the fallback's verdict when it actually ran;
     *  a bound-stage timeout still outranks a fallback
     *  generic failure, and a rejected local answer is
     *  reported as such instead of a bare failure. */
    internal fun mergeStageResults(
        bound: DirectResult,
        ordinary: DirectResult,
    ): DirectResult = when {
        ordinary.outcome == DirectOutcome.OK -> ordinary
        ordinary.outcome == DirectOutcome.REFUSED -> ordinary
        ordinary.outcome == DirectOutcome.LOCAL_ANSWER -> ordinary
        ordinary.outcome == DirectOutcome.TIMEOUT -> ordinary
        bound.outcome == DirectOutcome.TIMEOUT -> bound
        ordinary.outcome != DirectOutcome.NO_DIRECT_PATH -> ordinary
        else -> bound
    }

    /**
     * Race attempts, first accepted OK wins. An OK that
     * [acceptOk] rejects (ordinary <3ms under a TUN) is
     * recorded as LOCAL_ANSWER and the race continues — it
     * must never end the probe with fake ms. Completed
     * futures are removed from the pending set: re-counting
     * a finished future once ended every TCP probe in ~60ms
     * (Yi 2026-12-22 v0.1.1).
     */
    internal fun raceDirectResults(
        attempts: List<() -> DirectResult>,
        timeoutMs: Int,
        acceptOk: (DirectResult) -> Boolean,
    ): DirectResult {
        if (attempts.size == 1) {
            val only = attempts[0]()
            return if (only.outcome == DirectOutcome.OK &&
                !acceptOk(only)
            ) {
                DirectResult(
                    DirectOutcome.LOCAL_ANSWER, only.elapsedMs,
                )
            } else {
                only
            }
        }
        val pending = attempts.map {
            racePool.submit<DirectResult> { it() }
        }.toMutableList()
        val deadline = System.nanoTime() +
            timeoutMs * 1_000_000L + 500_000_000L
        var sawRefused = false
        var sawTimeout = false
        var sawFailed = false
        var sawNoDirectPath = false
        var sawLocalAnswer = false
        var bestElapsed = 0L
        while (pending.isNotEmpty() && System.nanoTime() < deadline) {
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val f = iterator.next()
                if (!f.isDone) continue
                iterator.remove()
                val result = runCatching { f.get() }.getOrNull()
                when (result?.outcome) {
                    DirectOutcome.OK -> {
                        if (acceptOk(result)) {
                            pending.forEach { it.cancel(true) }
                            return result
                        }
                        sawLocalAnswer = true
                        bestElapsed = result.elapsedMs
                    }
                    DirectOutcome.REFUSED -> sawRefused = true
                    DirectOutcome.TIMEOUT -> sawTimeout = true
                    DirectOutcome.NO_DIRECT_PATH ->
                        sawNoDirectPath = true
                    DirectOutcome.LOCAL_ANSWER ->
                        sawLocalAnswer = true
                    else -> sawFailed = true
                }
            }
            if (pending.isNotEmpty()) Thread.sleep(5)
        }
        val unfinished = pending.isNotEmpty()
        pending.forEach { it.cancel(true) }
        val outcome = when {
            sawRefused && !unfinished -> DirectOutcome.REFUSED
            sawTimeout || unfinished -> DirectOutcome.TIMEOUT
            sawRefused -> DirectOutcome.REFUSED
            // A rejected local answer proves something answered
            // locally; say so instead of unreachable.
            sawLocalAnswer && !sawFailed ->
                DirectOutcome.LOCAL_ANSWER
            // NO_DIRECT_PATH only when every attempt failed to
            // bind/force: a bound attempt that failed otherwise
            // proves a direct path existed.
            sawNoDirectPath && !sawFailed ->
                DirectOutcome.NO_DIRECT_PATH
            else -> DirectOutcome.FAILED
        }
        return DirectResult(outcome, bestElapsed)
    }

    /** Outcome-only race kept for the regression tests that
     *  pin the pending-set accounting. */
    internal fun raceDirectOutcomes(
        attempts: List<() -> DirectOutcome>,
        timeoutMs: Int,
    ): DirectOutcome = raceDirectResults(
        attempts.map { attempt -> { timed(attempt) } },
        timeoutMs,
    ) { true }.outcome

    /**
     * One QUIC VN datagram exchange, bound path first with
     * the same ordinary-direct fallback as [tcp] (v0.1.14:
     * hy2/tuic timed out for every node in v0.1.13).
     * Retransmits within each stage's budget — one lost
     * packet or reply must not read as a dead node.
     */
    fun udpExchange(
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        tunnelActive: Boolean,
        boundOnly: Boolean = false,
        accept: (ByteArray, Int) -> Boolean,
    ): DirectResult {
        val physicals = currentPhysicalInterfaces().take(3)
        val boundBudget = if (boundOnly) {
            timeoutMs
        } else {
            boundStageBudgetMs(timeoutMs)
        }
        fun attempt(
            physical: PhysicalInterface?,
            mode: BindMode,
            budgetMs: Int,
        ): () -> DirectResult = {
            timed {
                var outcome = DirectOutcome.TIMEOUT
                val deadline = System.nanoTime() +
                    budgetMs * 1_000_000L
                while (System.nanoTime() < deadline) {
                    val left = ((deadline - System.nanoTime()) /
                        1_000_000).toInt().coerceAtLeast(1)
                    val slice = minOf(left, 120)
                    when (udpRequest(
                        physical, target, port, packet, slice,
                        accept, mode,
                    )) {
                        is UdpDirectResult.Reply -> {
                            outcome = DirectOutcome.OK
                            break
                        }
                        // Bind/force failure will not heal by
                        // retransmitting: report it at once so
                        // the fallback stage starts immediately.
                        UdpDirectResult.NoDirectPath -> {
                            outcome = DirectOutcome.NO_DIRECT_PATH
                            break
                        }
                        UdpDirectResult.NoAnswer -> Unit
                    }
                }
                outcome
            }
        }
        val boundAttempts = physicals.map {
            attempt(it, BindMode.FORCED, boundBudget)
        }
        val bound = if (boundAttempts.isEmpty()) {
            DirectResult(DirectOutcome.NO_DIRECT_PATH, 0)
        } else {
            raceDirectResults(boundAttempts, boundBudget) { true }
        }
        if (boundOnly || bound.outcome == DirectOutcome.OK) {
            return bound
        }
        val remaining = (timeoutMs - boundBudget).coerceAtLeast(500)
        val ordinaryAttempts = physicals.map {
            attempt(it, BindMode.SOURCE_ONLY, remaining)
        } + attempt(null, BindMode.UNBOUND, remaining)
        val ordinary = raceDirectResults(
            ordinaryAttempts, remaining,
        ) { acceptOrdinaryResult(it.elapsedMs, tunnelActive) }
        return mergeStageResults(bound, ordinary)
    }

    internal fun udpRequest(
        physical: PhysicalInterface?,
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean = { _, _ -> true },
        mode: BindMode = BindMode.FORCED,
    ): UdpDirectResult = if (isWindows) {
        WinsockDirect.udp(
            physical, target, port, packet, timeoutMs, accept, mode,
        )
    } else {
        NioDirect.udp(
            physical, target, port, packet, timeoutMs, accept, mode,
        )
    }


    private val DNS_SERVERS: List<InetAddress> = listOf(
        "223.5.5.5", "1.1.1.1", "8.8.8.8",
    ).map { InetAddress.getByName(it) }

    // Literal-IP DoH endpoints (certificates carry the IP
    // SANs); raced only after bound direct UDP fails.
    private val DOH_ENDPOINTS: List<String> = listOf(
        "https://223.5.5.5/dns-query",
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/dns-query",
    )
}

internal const val DNS_TYPE_A = 1
internal const val DNS_TYPE_AAAA = 28

private fun literalAddress(host: String): InetAddress? {
    val h = host.trim().removeSurrounding("[", "]")
    val isV4 = h.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
    val isV6 = h.contains(':') && h.all { it.isDigit() || it in "abcdefABCDEF:." }
    if (!isV4 && !isV6) return null
    return try {
        InetAddress.getByName(h)
    } catch (e: Exception) {
        null
    }
}

/** Minimal DNS query (RD set, one question). Null on a bad name. */
internal fun buildDnsQuery(host: String, type: Int): ByteArray? {
    val labels = host.trim().trimEnd('.').split('.')
    if (labels.any { it.isEmpty() || it.length > 63 }) return null
    if (labels.any { label -> label.any { it.code > 127 } }) return null
    val id = SecureRandom().nextInt(0x10000)
    val out = mutableListOf<Byte>()
    fun u16(v: Int) {
        out += (v shr 8).toByte(); out += v.toByte()
    }
    u16(id); u16(0x0100); u16(1); u16(0); u16(0); u16(0)
    for (label in labels) {
        out += label.length.toByte()
        label.forEach { out += it.code.toByte() }
    }
    out += 0; u16(type); u16(1)
    return out.toByteArray()
}

/** Extract A/AAAA answers, following compression pointers. */
internal fun parseDnsAnswers(data: ByteArray, type: Int): List<InetAddress> {
    if (data.size < 12) return emptyList()
    fun u16(off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
    val qd = u16(4)
    val an = u16(6)
    var off = 12
    fun skipName(start: Int): Int {
        var i = start
        while (i < data.size) {
            val len = data[i].toInt() and 0xFF
            if (len == 0) return i + 1
            if (len and 0xC0 == 0xC0) return i + 2
            i += 1 + len
        }
        return -1
    }
    repeat(qd) {
        off = skipName(off)
        if (off < 0 || off + 4 > data.size) return emptyList()
        off += 4
    }
    val found = mutableListOf<InetAddress>()
    repeat(an) {
        off = skipName(off)
        if (off < 0 || off + 10 > data.size) return found
        val rtype = u16(off)
        val rdlen = u16(off + 8)
        val rdata = off + 10
        if (rdata + rdlen > data.size) return found
        if (rtype == type && (rdlen == 4 || rdlen == 16)) {
            runCatching {
                found += InetAddress.getByAddress(
                    data.copyOfRange(rdata, rdata + rdlen),
                )
            }
        }
        off = rdata + rdlen
    }
    return found
}

// ---------- NIO path (Linux / macOS) ----------

/** Bind/force failure: this attempt has no direct path. */
private class NoDirectPathException(cause: Throwable? = null) :
    Exception(cause)

private object NioDirect {
    fun tcp(
        physical: PhysicalInterface?,
        target: InetAddress,
        port: Int,
        timeoutMs: Int,
        mode: BindMode,
    ): DirectOutcome {
        val local = if (mode == BindMode.UNBOUND) {
            null
        } else {
            physical?.localFor(target)
                ?: return DirectOutcome.NO_DIRECT_PATH
        }
        if (local != null &&
            (local is Inet6Address) != (target is Inet6Address)
        ) {
            return DirectOutcome.NO_DIRECT_PATH
        }
        return try {
            SocketChannel.open().use { channel ->
                if (physical != null && local != null) {
                    bindToPhysical(channel, physical, local, mode)
                }
                channel.configureBlocking(false)
                if (channel.connect(InetSocketAddress(target, port))) {
                    return DirectOutcome.OK
                }
                Selector.open().use { selector ->
                    channel.register(selector, SelectionKey.OP_CONNECT)
                    if (selector.select(timeoutMs.toLong()) == 0) {
                        return DirectOutcome.TIMEOUT
                    }
                    try {
                        if (channel.finishConnect()) DirectOutcome.OK
                        else DirectOutcome.FAILED
                    } catch (e: java.net.ConnectException) {
                        DirectOutcome.REFUSED
                    }
                }
            }
        } catch (e: NoDirectPathException) {
            DirectOutcome.NO_DIRECT_PATH
        } catch (e: java.net.ConnectException) {
            DirectOutcome.REFUSED
        } catch (e: Exception) {
            DirectOutcome.FAILED
        }
    }

    fun udp(
        physical: PhysicalInterface?,
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean,
        mode: BindMode,
    ): UdpDirectResult {
        val local = if (mode == BindMode.UNBOUND) {
            null
        } else {
            physical?.localFor(target)
                ?: return UdpDirectResult.NoDirectPath
        }
        if (local != null &&
            (local is Inet6Address) != (target is Inet6Address)
        ) {
            return UdpDirectResult.NoDirectPath
        }
        return try {
            DatagramChannel.open().use { channel ->
                if (physical != null && local != null) {
                    bindToPhysical(channel, physical, local, mode)
                }
                channel.configureBlocking(false)
                channel.connect(InetSocketAddress(target, port))
                channel.send(ByteBuffer.wrap(packet), InetSocketAddress(target, port))
                val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                Selector.open().use { selector ->
                    channel.register(selector, SelectionKey.OP_READ)
                    val buffer = ByteBuffer.allocate(2048)
                    while (true) {
                        val left = (deadline - System.nanoTime()) / 1_000_000
                        if (left <= 0) return UdpDirectResult.NoAnswer
                        if (selector.select(left) == 0) {
                            return UdpDirectResult.NoAnswer
                        }
                        buffer.clear()
                        channel.receive(buffer) ?: continue
                        val bytes = ByteArray(buffer.position())
                        buffer.flip(); buffer.get(bytes)
                        if (accept(bytes, bytes.size)) {
                            return UdpDirectResult.Reply(bytes)
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    UdpDirectResult.NoAnswer
                }
            }
        } catch (e: NoDirectPathException) {
            UdpDirectResult.NoDirectPath
        } catch (e: Exception) {
            UdpDirectResult.NoAnswer
        }
    }

    /**
     * Source-bind (+ egress-force in FORCED mode), failures
     * are NOT silent: a failed source bind, or a force
     * option the JDK exposes but refuses, is NoDirectPath
     * for this attempt — the caller then falls back to an
     * ordinary direct attempt instead of quietly riding
     * the TUN inside the bound stage. Only when the JDK
     * exposes no force option at all (some macOS JDKs) does
     * the FORCED source bind stand alone.
     */
    private fun bindToPhysical(
        channel: java.nio.channels.NetworkChannel,
        physical: PhysicalInterface,
        local: InetAddress,
        mode: BindMode,
    ) {
        try {
            channel.bind(InetSocketAddress(local, 0))
        } catch (e: Exception) {
            throw NoDirectPathException(e)
        }
        if (mode != BindMode.FORCED) return
        // SO_BINDTODEVICE (Linux) / IP_BOUND_IF (macOS) are not
        // public ExtendedSocketOptions fields on every JDK, so
        // look them up among the channel's supported options.
        val forceOption = channel.supportedOptions().firstOrNull {
            it.name() == "SO_BINDTODEVICE" || it.name() == "IP_BOUND_IF"
        } ?: return
        val ni = runCatching {
            NetworkInterface.getByIndex(physical.index)
        }.getOrNull() ?: throw NoDirectPathException()
        try {
            @Suppress("UNCHECKED_CAST")
            channel.setOption(
                forceOption as java.net.SocketOption<NetworkInterface>, ni,
            )
        } catch (e: Exception) {
            throw NoDirectPathException(e)
        }
    }
}

// ---------- Winsock path (Windows) ----------

private interface Ws2_32 : Library {
    fun WSAStartup(version: Short, data: Pointer): Int
    fun WSAGetLastError(): Int
    fun socket(af: Int, type: Int, protocol: Int): Long
    fun setsockopt(s: Long, level: Int, opt: Int, value: Pointer, len: Int): Int
    fun bind(s: Long, addr: Pointer, len: Int): Int
    fun connect(s: Long, addr: Pointer, len: Int): Int
    fun ioctlsocket(s: Long, cmd: Int, arg: Pointer): Int
    fun select(nfds: Int, read: Pointer?, write: Pointer?, except: Pointer?, timeout: Pointer): Int
    fun getsockopt(s: Long, level: Int, opt: Int, value: Pointer, len: Pointer): Int
    fun sendto(s: Long, buf: Pointer, len: Int, flags: Int, addr: Pointer, addrLen: Int): Int
    fun recvfrom(s: Long, buf: Pointer, len: Int, flags: Int, addr: Pointer?, addrLen: Pointer?): Int
    fun closesocket(s: Long): Int
}

private object WinsockDirect {
    private const val AF_INET = 2
    private const val AF_INET6 = 23
    private const val SOCK_STREAM = 1
    private const val SOCK_DGRAM = 2
    private const val IPPROTO_TCP = 6
    private const val IPPROTO_UDP = 17
    private const val IPPROTO_IP = 0
    private const val IPPROTO_IPV6 = 41
    private const val IP_UNICAST_IF = 31
    private const val IPV6_UNICAST_IF = 31
    private const val SOL_SOCKET = 0xFFFF
    private const val SO_ERROR = 0x1007
    private const val SO_RCVTIMEO = 0x1006
    private const val FIONBIO = 0x8004667E.toInt()
    private const val WSAEWOULDBLOCK = 10035
    private const val WSAECONNREFUSED = 10061
    private const val WSAETIMEDOUT = 10060

    private val ws: Ws2_32? by lazy {
        try {
            val lib = Native.load("ws2_32", Ws2_32::class.java)
            val data = Memory(512)
            if (lib.WSAStartup(0x0202, data) != 0) null else lib
        } catch (e: Throwable) {
            null
        }
    }

    private fun sockaddr(address: InetAddress, port: Int): Memory {
        return if (address is Inet6Address) {
            Memory(28).apply {
                clear()
                setShort(0, AF_INET6.toShort())
                setByte(2, (port shr 8).toByte())
                setByte(3, port.toByte())
                write(8, address.address, 0, 16)
                setInt(24, address.scopeId)
            }
        } else {
            Memory(16).apply {
                clear()
                setShort(0, AF_INET.toShort())
                setByte(2, (port shr 8).toByte())
                setByte(3, port.toByte())
                write(4, address.address, 0, 4)
            }
        }
    }

    /**
     * Open a probe socket in [mode].
     *
     * FORCED (v0.1.14): IP_UNICAST_IF / IPV6_UNICAST_IF
     * egress forcing AND the source bind must both succeed,
     * with the adapter's TRUE index from
     * GetAdaptersAddresses matched by source IP (IfIndex
     * for IPv4, Ipv6IfIndex for IPv6). The JDK's
     * NetworkInterface.index is Ipv6IfIndex on Windows —
     * feeding it to IP_UNICAST_IF was the v0.1.13
     * all-nodes-fail bug — so an unverified IPv4 index is
     * never forced; the attempt reports NO_DIRECT_PATH and
     * the caller falls back to ordinary direct. The option
     * is read back after setsockopt (MSDN: get returns host
     * byte order) and a mismatch also fails the attempt.
     * SOURCE_ONLY binds the physical source address only;
     * UNBOUND binds nothing. Any failure returns -1.
     */
    private fun openBound(
        physical: PhysicalInterface?,
        target: InetAddress,
        stream: Boolean,
        mode: BindMode,
    ): Long {
        val lib = ws ?: return -1
        val v6 = target is Inet6Address
        val local = if (mode == BindMode.UNBOUND) {
            null
        } else {
            physical?.localFor(target)
        }
        if (mode != BindMode.UNBOUND &&
            (local == null || (local is Inet6Address) != v6)
        ) {
            return -1
        }
        val s = lib.socket(
            if (v6) AF_INET6 else AF_INET,
            if (stream) SOCK_STREAM else SOCK_DGRAM,
            if (stream) IPPROTO_TCP else IPPROTO_UDP,
        )
        if (s == -1L) return -1
        if (mode == BindMode.FORCED) {
            val index = WindowsAdapterIndices.indexFor(local!!)
                ?: if (v6) physical!!.index else null
            if (index == null || index <= 0) {
                lib.closesocket(s)
                return -1
            }
            val optBytes = unicastIfOptionBytes(index, v6)
            val opt = Memory(4).apply {
                write(0, optBytes, 0, 4)
            }
            val rc = lib.setsockopt(
                s,
                if (v6) IPPROTO_IPV6 else IPPROTO_IP,
                if (v6) IPV6_UNICAST_IF else IP_UNICAST_IF,
                opt, 4,
            )
            if (rc != 0) {
                lib.closesocket(s)
                return -1
            }
            // Read back: get returns the index in host byte
            // order for both families (MSDN). A mismatch
            // means the force did not land where intended.
            val readback = Memory(4)
            val readbackLen = Memory(4).apply { setInt(0, 4) }
            val grc = lib.getsockopt(
                s,
                if (v6) IPPROTO_IPV6 else IPPROTO_IP,
                if (v6) IPV6_UNICAST_IF else IP_UNICAST_IF,
                readback, readbackLen,
            )
            if (grc != 0 || readback.getInt(0) != index) {
                lib.closesocket(s)
                return -1
            }
        }
        if (local != null) {
            val bindAddr = sockaddr(local, 0)
            if (lib.bind(s, bindAddr, bindAddr.size().toInt()) != 0) {
                lib.closesocket(s)
                return -1
            }
        }
        return s
    }

    fun tcp(
        physical: PhysicalInterface?,
        target: InetAddress,
        port: Int,
        timeoutMs: Int,
        mode: BindMode,
    ): DirectOutcome {
        val lib = ws ?: return DirectOutcome.NO_DIRECT_PATH
        val s = openBound(physical, target, stream = true, mode)
        if (s == -1L) return DirectOutcome.NO_DIRECT_PATH
        try {
            val nonBlock = Memory(4).apply { setInt(0, 1) }
            lib.ioctlsocket(s, FIONBIO, nonBlock)
            val addr = sockaddr(target, port)
            if (lib.connect(s, addr, addr.size().toInt()) == 0) {
                return DirectOutcome.OK
            }
            val err = lib.WSAGetLastError()
            if (err == WSAECONNREFUSED) return DirectOutcome.REFUSED
            if (err != WSAEWOULDBLOCK) return DirectOutcome.FAILED
            fun fdSet(): Memory = Memory(8 + 64 * 8).apply {
                clear()
                setInt(0, 1)
                setLong(8, s)
            }
            val writeSet = fdSet()
            val exceptSet = fdSet()
            val timeval = Memory(8).apply {
                setInt(0, timeoutMs / 1000)
                setInt(4, (timeoutMs % 1000) * 1000)
            }
            val ready = lib.select(0, null, writeSet, exceptSet, timeval)
            if (ready == 0) return DirectOutcome.TIMEOUT
            if (ready < 0) return DirectOutcome.FAILED
            val soError = Memory(4)
            val len = Memory(4).apply { setInt(0, 4) }
            if (lib.getsockopt(s, SOL_SOCKET, SO_ERROR, soError, len) != 0) {
                return DirectOutcome.FAILED
            }
            return when (soError.getInt(0)) {
                0 -> DirectOutcome.OK
                WSAECONNREFUSED -> DirectOutcome.REFUSED
                WSAETIMEDOUT -> DirectOutcome.TIMEOUT
                else -> DirectOutcome.FAILED
            }
        } finally {
            lib.closesocket(s)
        }
    }

    fun udp(
        physical: PhysicalInterface?,
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean,
        mode: BindMode,
    ): UdpDirectResult {
        val lib = ws ?: return UdpDirectResult.NoDirectPath
        val s = openBound(physical, target, stream = false, mode)
        if (s == -1L) return UdpDirectResult.NoDirectPath
        try {
            val addr = sockaddr(target, port)
            val buf = Memory(packet.size.toLong()).apply {
                write(0, packet, 0, packet.size)
            }
            if (lib.sendto(s, buf, packet.size, 0, addr, addr.size().toInt()) < 0) {
                return UdpDirectResult.NoAnswer
            }
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            val recvBuf = Memory(2048)
            while (true) {
                val left = ((deadline - System.nanoTime()) / 1_000_000)
                    .toInt()
                if (left <= 0) return UdpDirectResult.NoAnswer
                val timeout = Memory(4).apply { setInt(0, left) }
                lib.setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, timeout, 4)
                val n = lib.recvfrom(s, recvBuf, 2048, 0, null, null)
                if (n <= 0) return UdpDirectResult.NoAnswer
                val bytes = recvBuf.getByteArray(0, n)
                if (accept(bytes, n)) {
                    return UdpDirectResult.Reply(bytes)
                }
            }
        } finally {
            lib.closesocket(s)
        }
    }
}

// ---------- Windows adapter indices (iphlpapi) ----------

private interface IpHlpApi : Library {
    fun GetAdaptersAddresses(
        family: Int,
        flags: Int,
        reserved: Pointer?,
        addresses: Pointer,
        sizePointer: Pointer,
    ): Int
}

/**
 * True per-family adapter indices from GetAdaptersAddresses,
 * matched by the adapter's unicast source address.
 *
 * This exists because the JDK's NetworkInterface.index on
 * Windows is the adapter's Ipv6IfIndex (OpenJDK
 * NetworkInterface_winXP.c: "the java.net.NetworkInterface
 * abstraction only has index so the Ipv6IfIndex needs to map
 * onto index"). IP_UNICAST_IF needs the IPv4 IfIndex; the
 * two differ on many machines, and forcing egress with the
 * IPv6 index blackholes/unreachables every probe — the
 * v0.1.13 all-nodes-fail bug (VLESS 不可达, hy2/tuic 超时,
 * while setsockopt/bind themselves succeeded).
 *
 * x64 IP_ADAPTER_ADDRESSES_LH layout: Length@0, IfIndex@4,
 * Next@8, AdapterName@16, FirstUnicastAddress@24, …,
 * OperStatus@104, Ipv6IfIndex@108. Unicast address node:
 * Next@8, Address.lpSockaddr@16. Results cached 30s; any
 * failure returns null and the caller falls back instead of
 * forcing with an unverified index.
 */
private object WindowsAdapterIndices {
    private const val AF_UNSPEC = 0
    private const val GAA_SKIP_ANYCAST = 0x0002
    private const val GAA_SKIP_MULTICAST = 0x0004
    private const val GAA_SKIP_DNS_SERVER = 0x0008
    private const val ERROR_BUFFER_OVERFLOW = 111
    private const val CACHE_TTL_MS = 30_000L

    // x64 structure offsets (see class doc).
    private const val OFF_IF_INDEX = 4L
    private const val OFF_NEXT = 8L
    private const val OFF_FIRST_UNICAST = 24L
    private const val OFF_IPV6_IF_INDEX = 108L
    private const val OFF_UNICAST_NEXT = 8L
    private const val OFF_UNICAST_SOCKADDR = 16L

    private val api: IpHlpApi? by lazy {
        try {
            Native.load("iphlpapi", IpHlpApi::class.java)
        } catch (e: Throwable) {
            null
        }
    }

    /** address bytes (hex) -> (IfIndex, Ipv6IfIndex) */
    @Volatile
    private var cache: Map<String, Pair<Int, Int>> = emptyMap()

    @Volatile
    private var cacheAtMs: Long = 0

    /** The index IP_UNICAST_IF / IPV6_UNICAST_IF needs for
     *  the adapter owning [local], or null when unknown. */
    fun indexFor(local: InetAddress): Int? {
        val key = local.address.joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
        val entry = synchronized(this) {
            if (System.currentTimeMillis() - cacheAtMs > CACHE_TTL_MS) {
                cache = loadAdapters()
                cacheAtMs = System.currentTimeMillis()
            }
            cache[key]
        } ?: return null
        val index = if (local is Inet6Address) entry.second
        else entry.first
        return index.takeIf { it > 0 }
    }

    private fun loadAdapters(): Map<String, Pair<Int, Int>> {
        val lib = api ?: return emptyMap()
        if (Native.POINTER_SIZE != 8) return emptyMap()
        return try {
            var size = 16 * 1024
            var buffer: Memory? = null
            var rc = ERROR_BUFFER_OVERFLOW
            var guard = 0
            while (rc == ERROR_BUFFER_OVERFLOW && guard++ < 4) {
                buffer = Memory(size.toLong())
                val sizePtr = Memory(4).apply { setInt(0, size) }
                rc = lib.GetAdaptersAddresses(
                    AF_UNSPEC,
                    GAA_SKIP_ANYCAST or GAA_SKIP_MULTICAST or
                        GAA_SKIP_DNS_SERVER,
                    null, buffer, sizePtr,
                )
                size = sizePtr.getInt(0)
            }
            if (rc != 0 || buffer == null) return emptyMap()
            val found = mutableMapOf<String, Pair<Int, Int>>()
            var adapter: Pointer? = buffer
            var hops = 0
            while (adapter != null && hops++ < 256) {
                val ifIndex = adapter.getInt(OFF_IF_INDEX)
                val ipv6IfIndex = adapter.getInt(OFF_IPV6_IF_INDEX)
                var unicast = adapter.getPointer(OFF_FIRST_UNICAST)
                var uHops = 0
                while (unicast != null && uHops++ < 256) {
                    val sockaddr =
                        unicast.getPointer(OFF_UNICAST_SOCKADDR)
                    if (sockaddr != null) {
                        val family = sockaddr.getShort(0).toInt()
                        val addrBytes = when (family) {
                            2 -> sockaddr.getByteArray(4, 4)
                            23 -> sockaddr.getByteArray(8, 16)
                            else -> null
                        }
                        if (addrBytes != null) {
                            val key = addrBytes.joinToString("") {
                                "%02x".format(it.toInt() and 0xFF)
                            }
                            found[key] = ifIndex to ipv6IfIndex
                        }
                    }
                    unicast = unicast.getPointer(OFF_UNICAST_NEXT)
                }
                adapter = adapter.getPointer(OFF_NEXT)
            }
            found
        } catch (e: Throwable) {
            emptyMap()
        }
    }
}

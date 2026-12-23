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
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
 * No physical interface or a failed interface bind is an honest
 * failure — never a silent fallback onto the tunnel.
 * Yi 2026-12-23 v0.1.13: this is the ONLY latency path. No
 * system resolver, no DoH, no system proxy, no unbound socket:
 * on Windows IP_UNICAST_IF egress forcing AND the source bind
 * must both succeed, any failure is NO_DIRECT_PATH.
 * Endpoints and hostnames are never logged or persisted.
 */

internal enum class DirectOutcome {
    OK, REFUSED, TIMEOUT, FAILED,

    /** No physical interface could be bound + egress-forced.
     *  Never falls back to TUN/system routing (v0.1.13). */
    NO_DIRECT_PATH,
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

internal fun currentPhysicalInterfaces(): List<PhysicalInterface> = try {
    val candidates = NetworkInterface.getNetworkInterfaces().toList()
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
    selectPhysicalInterfaces(candidates)
} catch (e: Exception) {
    emptyList()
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
        if (physicals.isEmpty()) return DirectResolveResult.NoDirectPath
        val deadline = System.nanoTime() + budgetMs * 1_000_000
        fun remainingMs(): Long =
            ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
        // Track whether any query actually left through a bound
        // physical interface: all-bind-failed is NO_DIRECT_PATH,
        // bound-but-unanswered is an honest DNS failure.
        var sawBoundQuery = false
        var sawBindFailure = false
        for (type in listOf(DNS_TYPE_A, DNS_TYPE_AAAA)) {
            if (remainingMs() <= 100) break
            val query = buildDnsQuery(host, type)
                ?: return DirectResolveResult.DnsFailed
            val perQuery = minOf(900L, remainingMs()).toInt()
            // Physical-interface-bound direct UDP only (v0.1.13):
            // no system resolver, no DoH, no proxy — a TUN
            // fake-IP answer can never enter here.
            val futures = physicals.flatMap { physical ->
                DNS_SERVERS.map { server ->
                    racePool.submit<UdpDirectResult> {
                        udpRequest(physical, server, 53, query, perQuery)
                    }
                }
            }
            val waitDeadline = System.nanoTime() +
                minOf(perQuery.toLong(), remainingMs()) * 1_000_000
            var found: List<InetAddress> = emptyList()
            var pending = futures.size
            val harvested = BooleanArray(futures.size)
            while (pending > 0 && System.nanoTime() < waitDeadline) {
                for ((i, f) in futures.withIndex()) {
                    if (harvested[i] || !f.isDone) continue
                    harvested[i] = true
                    pending--
                    when (val r = runCatching { f.get() }.getOrNull()) {
                        is UdpDirectResult.Reply -> {
                            sawBoundQuery = true
                            val answers = parseDnsAnswers(r.bytes, type)
                                .filter { isPublicUnicast(it) }
                            if (answers.isNotEmpty()) found = answers
                        }
                        UdpDirectResult.NoAnswer -> sawBoundQuery = true
                        UdpDirectResult.NoDirectPath ->
                            sawBindFailure = true
                        null -> Unit
                    }
                    if (found.isNotEmpty()) break
                }
                if (found.isNotEmpty()) break
                if (pending > 0) Thread.sleep(10)
            }
            // Unfinished queries are not bind failures (those
            // return immediately): never call this NO_DIRECT_PATH
            // while a bound query may still be in flight.
            if (pending > 0) sawBoundQuery = true
            futures.forEach { it.cancel(true) }
            if (found.isNotEmpty()) {
                val distinct = found.distinct()
                dnsCache[host] = CachedDns(now + 5 * 60_000, distinct)
                return DirectResolveResult.Addresses(distinct)
            }
            if (type == DNS_TYPE_A && remainingMs() <= 100) break
        }
        return if (sawBindFailure && !sawBoundQuery) {
            DirectResolveResult.NoDirectPath
        } else {
            DirectResolveResult.DnsFailed
        }
    }

    fun tcp(
        target: InetAddress,
        port: Int,
        timeoutMs: Int,
    ): DirectOutcome {
        val physicals = currentPhysicalInterfaces().take(3)
        if (physicals.isEmpty()) return DirectOutcome.NO_DIRECT_PATH
        // Race every candidate interface, each one egress-forced
        // + source-bound (v0.1.13: the source-bind-only Windows
        // mode is gone — it could ride the TUN and answer in
        // 1ms). One wrong pick must not blackhole every node.
        // First OK wins; REFUSED only if some attempt was
        // refused and none connected; TIMEOUT if all attempts
        // timed out; NO_DIRECT_PATH if none could bind/force.
        val attempts: List<() -> DirectOutcome> = physicals.map { physical ->
            if (isWindows) {
                { WinsockDirect.tcp(physical, target, port, timeoutMs) }
            } else {
                { NioDirect.tcp(physical, target, port, timeoutMs) }
            }
        }
        if (attempts.size == 1) return attempts[0]()
        return raceDirectOutcomes(attempts, timeoutMs)
    }

    /**
     * Race attempts, first OK wins. Completed futures must be
     * removed from the pending set: the previous loop re-counted
     * the same finished future every pass (cancel(false) on a
     * completed future does not mark it cancelled), so one
     * fast-failing wrong-interface attempt made `done` reach the
     * attempt count in ~60ms and every TCP node reported Failed
     * before the correct interface finished its handshake
     * (Yi 2026-12-22 v0.1.1 screenshot: all VLESS Failed while
     * UDP hy2/tuic answered).
     */
    internal fun raceDirectOutcomes(
        attempts: List<() -> DirectOutcome>,
        timeoutMs: Int,
    ): DirectOutcome {
        val pending = attempts.map {
            racePool.submit<DirectOutcome> { it() }
        }.toMutableList()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L + 500_000_000L
        var sawRefused = false
        var sawTimeout = false
        var sawFailed = false
        var sawNoDirectPath = false
        while (pending.isNotEmpty() && System.nanoTime() < deadline) {
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val f = iterator.next()
                if (!f.isDone) continue
                iterator.remove()
                when (runCatching { f.get() }.getOrNull()) {
                    DirectOutcome.OK -> {
                        pending.forEach { it.cancel(true) }
                        return DirectOutcome.OK
                    }
                    DirectOutcome.REFUSED -> sawRefused = true
                    DirectOutcome.TIMEOUT -> sawTimeout = true
                    DirectOutcome.NO_DIRECT_PATH ->
                        sawNoDirectPath = true
                    else -> sawFailed = true
                }
            }
            if (pending.isNotEmpty()) Thread.sleep(5)
        }
        val unfinished = pending.isNotEmpty()
        pending.forEach { it.cancel(true) }
        return when {
            sawRefused && !unfinished -> DirectOutcome.REFUSED
            sawTimeout || unfinished -> DirectOutcome.TIMEOUT
            sawRefused -> DirectOutcome.REFUSED
            // NO_DIRECT_PATH only when every attempt failed to
            // bind/force: a bound attempt that failed otherwise
            // proves a direct path existed.
            sawNoDirectPath && !sawFailed ->
                DirectOutcome.NO_DIRECT_PATH
            else -> DirectOutcome.FAILED
        }
    }

    /** Send one datagram through a bound physical interface,
     *  return OK on the first reply passing [accept].
     *  Bind/force failure is NO_DIRECT_PATH, never silence.
     *  Races candidate interfaces like [tcp]. */
    fun udpExchange(
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean,
    ): DirectOutcome {
        val physicals = currentPhysicalInterfaces().take(3)
        if (physicals.isEmpty()) return DirectOutcome.NO_DIRECT_PATH
        // QUIC VN probe is a single UDP packet; one lost packet
        // or reply must not read as a dead node. Retransmit
        // within the same budget (real QUIC does the same), and
        // race interfaces through the same outcome racer as TCP
        // so a fast-failing interface cannot end the probe early.
        val attempts: List<() -> DirectOutcome> = physicals.map { physical ->
            {
                var outcome = DirectOutcome.TIMEOUT
                val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                while (System.nanoTime() < deadline) {
                    val left = ((deadline - System.nanoTime()) / 1_000_000)
                        .toInt().coerceAtLeast(1)
                    val slice = minOf(left, 120)
                    when (udpRequest(
                        physical, target, port, packet, slice, accept,
                    )) {
                        is UdpDirectResult.Reply -> {
                            outcome = DirectOutcome.OK
                            break
                        }
                        // Bind/force failure will not heal by
                        // retransmitting: report it at once.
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
        if (attempts.size == 1) return attempts[0]()
        return raceDirectOutcomes(attempts, timeoutMs)
    }

    internal fun udpRequest(
        physical: PhysicalInterface,
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean = { _, _ -> true },
    ): UdpDirectResult = if (isWindows) {
        WinsockDirect.udp(physical, target, port, packet, timeoutMs, accept)
    } else {
        NioDirect.udp(physical, target, port, packet, timeoutMs, accept)
    }

    private val DNS_SERVERS: List<InetAddress> = listOf(
        "223.5.5.5", "1.1.1.1", "8.8.8.8",
    ).map { InetAddress.getByName(it) }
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
        physical: PhysicalInterface,
        target: InetAddress,
        port: Int,
        timeoutMs: Int,
    ): DirectOutcome {
        val local = physical.localFor(target)
            ?: return DirectOutcome.NO_DIRECT_PATH
        if ((local is Inet6Address) != (target is Inet6Address)) {
            return DirectOutcome.NO_DIRECT_PATH
        }
        return try {
            SocketChannel.open().use { channel ->
                bindToPhysical(channel, physical, local)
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
        physical: PhysicalInterface,
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean,
    ): UdpDirectResult {
        val local = physical.localFor(target)
            ?: return UdpDirectResult.NoDirectPath
        if ((local is Inet6Address) != (target is Inet6Address)) {
            return UdpDirectResult.NoDirectPath
        }
        return try {
            DatagramChannel.open().use { channel ->
                bindToPhysical(channel, physical, local)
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
     * Source-bind + egress-force, failures are NOT silent
     * (v0.1.13): a failed source bind, or a force option the
     * JDK exposes but refuses, is NoDirectPath — the probe
     * must never quietly ride the TUN. Only when the JDK
     * exposes no force option at all (some macOS JDKs) does
     * the source bind stand alone.
     */
    private fun bindToPhysical(
        channel: java.nio.channels.NetworkChannel,
        physical: PhysicalInterface,
        local: InetAddress,
    ) {
        try {
            channel.bind(InetSocketAddress(local, 0))
        } catch (e: Exception) {
            throw NoDirectPathException(e)
        }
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

    /** Open a socket forced onto the physical interface.
     *  IP_UNICAST_IF / IPV6_UNICAST_IF egress forcing AND the
     *  source bind must BOTH succeed (v0.1.13): any failure
     *  returns -1 = NO_DIRECT_PATH, never an unbound socket
     *  that could ride the TUN and answer in 1ms. */
    private fun openBound(
        physical: PhysicalInterface,
        target: InetAddress,
        stream: Boolean,
    ): Long {
        val lib = ws ?: return -1
        val v6 = target is Inet6Address
        val s = lib.socket(
            if (v6) AF_INET6 else AF_INET,
            if (stream) SOCK_STREAM else SOCK_DGRAM,
            if (stream) IPPROTO_TCP else IPPROTO_UDP,
        )
        if (s == -1L) return -1
        val opt = Memory(4)
        // IP_UNICAST_IF takes the index in network byte order;
        // IPV6_UNICAST_IF in host order (MSDN).
        if (v6) {
            opt.setInt(0, physical.index)
        } else {
            opt.setByte(0, (physical.index shr 24).toByte())
            opt.setByte(1, (physical.index shr 16).toByte())
            opt.setByte(2, (physical.index shr 8).toByte())
            opt.setByte(3, physical.index.toByte())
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
        val local = physical.localFor(target)
        if (local == null || (local is Inet6Address) != v6) {
            lib.closesocket(s)
            return -1
        }
        val bindAddr = sockaddr(local, 0)
        if (lib.bind(s, bindAddr, bindAddr.size().toInt()) != 0) {
            lib.closesocket(s)
            return -1
        }
        return s
    }

    fun tcp(
        physical: PhysicalInterface,
        target: InetAddress,
        port: Int,
        timeoutMs: Int,
    ): DirectOutcome {
        val lib = ws ?: return DirectOutcome.NO_DIRECT_PATH
        val s = openBound(physical, target, stream = true)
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
        physical: PhysicalInterface,
        target: InetAddress,
        port: Int,
        packet: ByteArray,
        timeoutMs: Int,
        accept: (ByteArray, Int) -> Boolean,
    ): UdpDirectResult {
        val lib = ws ?: return UdpDirectResult.NoDirectPath
        val s = openBound(physical, target, stream = false)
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

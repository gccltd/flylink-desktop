package com.flylink.shared.core.account

import com.flylink.shared.core.ipc.Json
import com.flylink.shared.core.routing.SplitSettings
import com.flylink.shared.core.routing.projectToMihomo

/**
 * Subscription-link mode (user-pasted Clash / generic subscription).
 *
 * Display nodes reuse [parseSubscriptionNodes] (credentials never
 * enter [NodeItem]). In parallel, this file retains the raw proxy
 * configuration needed to actually connect, in memory only, after
 * a strict field whitelist: a subscription is third-party input and
 * must never reach the SYSTEM helper / Mihomo verbatim
 * (external-controller, allow-lan, script, providers, listeners and
 * every other non-whitelisted key are dropped here, and the helper
 * re-validates the generated single-node config independently).
 *
 * Supported protocols expand the account set with trojan/vmess,
 * which Mihomo speaks natively; account mode is unchanged.
 */
val SUPPORTED_SUB_LINK_PROTOCOLS = setOf(
    "ss", "vless", "hysteria2", "tuic", "trojan", "vmess",
)

/** Normalised protocol name (hy2 is the common hysteria2 alias). */
fun normalizeSubLinkProtocol(raw: String): String = when (val p = raw.trim().lowercase()) {
    "hy2" -> "hysteria2"
    "shadowsocks" -> "ss"
    else -> p
}

/** YAML value subset retained for one proxy (scalar / list / map). */
sealed interface SubYaml {
    data class Scalar(val value: String, val forceString: Boolean = false) : SubYaml
    data class Seq(val items: List<SubYaml>) : SubYaml
    data class Mapping(val fields: Map<String, SubYaml>) : SubYaml
}

/**
 * One retained raw proxy. [fields] is already whitelist-filtered and
 * contains credentials — memory only, never logged, never persisted,
 * never put in UI state. [server]/[port] are the endpoint identity
 * used for DNS resolution and the helper bypass route.
 */
class RawSubProxy(
    val protocol: String,
    val server: String,
    val port: Int,
    val fields: Map<String, SubYaml>,
) {
    override fun toString(): String =
        "RawSubProxy(protocol=$protocol, server=[REDACTED], port=$port, fields=${fields.keys})"
}

/** Import result: display nodes + raw proxies keyed by node id. */
class SubLinkImport(
    val nodes: List<NodeItem>,
    val rawByNodeId: Map<String, RawSubProxy>,
) {
    val connectableCount: Int get() = nodes.count { it.usable }
}

/**
 * Whole-package base64 layer of generic subscriptions: when the
 * artifact is neither Clash YAML nor a URI list but decodes (std or
 * URL-safe base64, whitespace tolerated) to one of those, use the
 * decoded text. Anything else is returned unchanged so the caller
 * reports an honest "no nodes" instead of guessing.
 */
fun decodeSubscriptionArtifact(artifact: String): String {
    val trimmed = artifact.trim()
    if (trimmed.contains("proxies:") || trimmed.contains("://")) return artifact
    val compact = trimmed.filter { !it.isWhitespace() }
    if (compact.length < 16) return artifact
    val bytes = decodeBase64(compact) ?: return artifact
    if (bytes.size > 4_000_000) return artifact
    val decoded = decodeUtf8(bytes)
    return if (decoded.contains("://") || decoded.contains("proxies:")) decoded else artifact
}

/** Base64 / base64url decode; null on any invalid character. */
internal fun decodeBase64(text: String): ByteArray? {
    val clean = text.trim().trimEnd('=')
    if (clean.isEmpty()) return null
    val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
    var acc = 0
    var accBits = 0
    for (c in clean) {
        val v = when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '+', '-' -> 62
            '/', '_' -> 63
            else -> return null
        }
        acc = (acc shl 6) or v
        accBits += 6
        if (accBits >= 8) {
            accBits -= 8
            out.add((acc shr accBits).toByte())
        }
    }
    return ByteArray(out.size) { out[it] }
}

internal fun decodeBase64ToString(text: String): String? =
    decodeBase64(text)?.let { decodeUtf8(it) }

/**
 * Parse a fetched subscription artifact (Clash YAML, URI list, or
 * base64-wrapped either) into display nodes plus retained raw
 * proxies. Limits mirror the display parsers: 4 MB / 512 nodes.
 */
fun parseSubscriptionLinkArtifact(artifact: String): SubLinkImport {
    if (artifact.length > 4_000_000) return SubLinkImport(emptyList(), emptyMap())
    val decoded = decodeSubscriptionArtifact(artifact)
    if (decoded.length > 4_000_000) return SubLinkImport(emptyList(), emptyMap())
    val display = parseSubscriptionNodes(decoded)
    val rawEntries = if (decoded.contains("proxies:")) {
        parseClashRawProxies(decoded)
    } else {
        parseUriRawProxies(decoded)
    }
    val rawById = LinkedHashMap<String, RawSubProxy>()
    val displayById = LinkedHashMap<String, NodeItem>()
    for (node in display) displayById[node.id] = node
    for ((id, name, raw) in rawEntries) {
        if (rawById.size >= 512 && id !in rawById) break
        if (raw != null) rawById[id] = raw
        val existing = displayById[id]
        val connectable = raw != null && isInfoNodeName(name).not()
        val supported = normalizeSubLinkProtocol(raw?.protocol ?: existing?.protocol ?: "") in
            SUPPORTED_SUB_LINK_PROTOCOLS && raw != null
        displayById[id] = (existing ?: NodeItem(
            id = id,
            name = name.take(128),
            protocol = raw?.protocol ?: "",
            supported = supported,
            info = isInfoNodeName(name),
        )).copy(
            protocol = raw?.protocol ?: existing?.protocol ?: "",
            supported = supported,
            // Subscription nodes never carry a Grant node id; the
            // local channel is their only connect path.
            grantNodeId = null,
            localConnectable = connectable && supported,
        )
    }
    // Display nodes with no retained raw proxy (unsupported protocol
    // or incomplete config) stay visible but honestly unusable.
    val nodes = displayById.values.map { node ->
        if (node.id in rawById) node else node.copy(
            supported = false,
            grantNodeId = null,
            localConnectable = false,
        )
    }.take(512)
    val keptIds = nodes.map { it.id }.toSet()
    return SubLinkImport(nodes, rawById.filterKeys { it in keptIds })
}

private data class RawEntry(val id: String, val name: String, val raw: RawSubProxy?)

// --- whitelist -------------------------------------------------------

/** Proxy keys that may reach Mihomo, per the audit whitelist. */
private val PROXY_FIELD_WHITELIST = setOf(
    "name", "type", "server", "port", "udp", "ip-version", "tfo", "mptcp",
    "keep-alive-interval", "fast-open",
    // ss
    "cipher", "password", "plugin", "plugin-opts", "udp-over-tcp",
    "udp-over-tcp-version",
    // vless / vmess / trojan
    "uuid", "alterId", "flow", "tls", "servername", "sni",
    "skip-cert-verify", "fingerprint", "client-fingerprint", "alpn",
    "network", "ws-opts", "grpc-opts", "h2-opts", "http-opts",
    "reality-opts", "encryption", "packet-encoding", "xudp",
    "global-padding", "authenticated-length",
    // hysteria2
    "auth", "obfs", "obfs-password", "ports", "up", "down",
    "recv-window-conn", "recv-window", "disable-mtu-discovery",
    // tuic
    "congestion-controller", "udp-relay-mode", "reduce-rtt",
    "heartbeat-interval", "disable-sni", "request-timeout",
    "max-udp-relay-packet-size",
)

/**
 * Keys rejected at any nesting depth, even inside *-opts maps.
 * ("port" is the proxy's own port and stays whitelisted; the
 * listener ports above are the abuse surface.)
 */
private val DANGEROUS_KEYS = setOf(
    "external-controller", "external-controller-tls", "external-ui",
    "external-ui-url", "allow-lan", "bind-address", "script",
    "proxy-providers", "rule-providers", "listeners",
    "socks-port", "mixed-port", "redir-port", "tproxy-port",
    "secret", "authentication", "skip-auth-prefixes", "lan-allowed-ips",
    "lan-disallowed-ips", "dialer-proxy", "interface-name",
    "routing-mark", "smux", "ss-opts", "restls-opts", "shadow-tls-opts",
)

private val NESTED_KEY_SHAPE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

private fun whitelistValue(key: String, value: SubYaml, depth: Int): SubYaml? {
    if (depth > 3) return null
    return when (value) {
        is SubYaml.Scalar -> value.takeIf { it.value.length <= 4096 }
        is SubYaml.Seq -> {
            val items = value.items.mapNotNull { whitelistValue(key, it, depth + 1) }
            // A list that loses entries to filtering is dropped whole
            // rather than silently changing meaning (e.g. alpn).
            if (items.size == value.items.size && items.size <= 32) {
                SubYaml.Seq(items)
            } else {
                null
            }
        }
        is SubYaml.Mapping -> {
            val out = LinkedHashMap<String, SubYaml>()
            for ((k, v) in value.fields) {
                if (k in DANGEROUS_KEYS || !NESTED_KEY_SHAPE.matches(k)) continue
                whitelistValue(k, v, depth + 1)?.let { out[k] = it }
            }
            if (out.isEmpty()) null else SubYaml.Mapping(out)
        }
    }
}

/** Filter one raw proxy map to the whitelist; null when unusable. */
private fun buildRawProxy(fields: Map<String, SubYaml>): RawSubProxy? {
    val kept = LinkedHashMap<String, SubYaml>()
    for ((key, value) in fields) {
        if (key !in PROXY_FIELD_WHITELIST || key in DANGEROUS_KEYS) continue
        whitelistValue(key, value, 0)?.let { kept[key] = it }
    }
    fun scalar(key: String): String? =
        (kept[key] as? SubYaml.Scalar)?.value?.trim()?.takeIf { it.isNotEmpty() }
    val protocol = normalizeSubLinkProtocol(scalar("type") ?: return null)
    if (protocol !in SUPPORTED_SUB_LINK_PROTOCOLS) return null
    val server = scalar("server") ?: return null
    if (server.any { it.isWhitespace() || it.code < 0x20 }) return null
    val port = scalar("port")?.toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    // Required credential material per protocol; a node missing it
    // is shown as unsupported instead of failing mysteriously later.
    val complete = when (protocol) {
        "ss" -> scalar("cipher") != null && scalar("password") != null
        "vless", "vmess" -> scalar("uuid") != null
        "trojan" -> scalar("password") != null
        "hysteria2" -> scalar("password") != null || scalar("auth") != null
        "tuic" -> scalar("uuid") != null
        else -> false
    }
    if (!complete) return null
    kept["type"] = SubYaml.Scalar(protocol, forceString = true)
    return RawSubProxy(protocol, server, port, kept)
}

// --- Clash YAML raw proxies ------------------------------------------

private data class YamlLine(val indent: Int, val content: String)

private fun yamlLines(text: String): List<YamlLine> =
    text.split('\n').mapNotNull { raw ->
        val line = raw.trimEnd('\r')
        if (line.isBlank()) return@mapNotNull null
        val trimmed = line.trim()
        if (trimmed.startsWith("#")) return@mapNotNull null
        YamlLine(line.length - line.trimStart().length, trimmed)
    }

/**
 * Minimal YAML subset parser for the `proxies:` list: block/flow
 * maps and lists, quoted/plain scalars. Anchors, tags and block
 * scalars are refused (that node becomes unusable, never guessed).
 */
private class YamlSubsetParser(private val lines: List<YamlLine>) {
    var index: Int = 0

    fun parseBlock(indent: Int): SubYaml? {
        if (index >= lines.size) return null
        val first = lines[index]
        if (first.indent < indent) return null
        return when {
            first.content == "-" || first.content.startsWith("- ") ->
                parseSeq(first.indent)
            isMapEntry(first.content) -> parseMap(first.indent)
            else -> {
                index++
                parseInline(first.content)
            }
        }
    }

    private fun parseSeq(indent: Int): SubYaml {
        val items = ArrayList<SubYaml>()
        while (index < lines.size) {
            val line = lines[index]
            if (line.indent != indent ||
                !(line.content == "-" || line.content.startsWith("- "))
            ) {
                break
            }
            val rest = line.content.removePrefix("-").trim()
            if (rest.isEmpty()) {
                index++
                parseBlock(indent + 1)?.let { items.add(it) }
            } else if (isMapEntry(rest)) {
                // "- name: X" opens a map whose following keys sit at
                // a deeper indent; rewrite this line in place.
                val saved = lines[index]
                val mutable = lines as? MutableList<YamlLine>
                if (mutable != null) {
                    mutable[index] = YamlLine(indent + 2, rest)
                    parseMap(indent + 2)?.let { items.add(it) }
                } else {
                    index++
                    items.add(SubYaml.Scalar(saved.content))
                }
            } else {
                index++
                parseInline(rest)?.let { items.add(it) }
            }
            if (items.size > 1024) break
        }
        return SubYaml.Seq(items)
    }

    private fun parseMap(indent: Int): SubYaml {
        val fields = LinkedHashMap<String, SubYaml>()
        while (index < lines.size) {
            val line = lines[index]
            if (line.indent != indent || !isMapEntry(line.content)) break
            val key = unquoteYamlKey(line.content.substringBefore(':').trim())
            val rest = line.content.substringAfter(':').trim()
            index++
            val value: SubYaml? = when {
                rest.isNotEmpty() -> parseInline(rest)
                index < lines.size && lines[index].indent > indent ->
                    parseBlock(lines[index].indent)
                index < lines.size && lines[index].indent == indent &&
                    (lines[index].content == "-" ||
                        lines[index].content.startsWith("- ")) ->
                    parseSeq(indent)
                else -> SubYaml.Scalar("")
            }
            if (key.isNotEmpty() && value != null && key !in fields) {
                fields[key] = value
            }
        }
        return SubYaml.Mapping(fields)
    }

    private fun isMapEntry(content: String): Boolean {
        if (content.startsWith("{") || content.startsWith("[")) return false
        val colon = content.indexOf(':')
        if (colon <= 0) return false
        val after = content.getOrNull(colon + 1)
        return after == null || after == ' '
    }

    private fun unquoteYamlKey(raw: String): String =
        raw.trim().trim('"', '\'')

    /** Inline flow value / scalar. */
    fun parseInline(text: String): SubYaml? {
        val t = text.trim()
        if (t.isEmpty()) return SubYaml.Scalar("")
        if (t.startsWith("&") || t.startsWith("*") || t.startsWith("!") ||
            t == "|" || t == ">" || t.startsWith("|-") || t.startsWith(">-")
        ) {
            return null
        }
        val flow = FlowParser(t)
        val value = flow.parseValue() ?: return null
        return if (flow.atEnd()) value else null
    }
}

private class FlowParser(private val text: String) {
    private var pos: Int = 0

    fun atEnd(): Boolean {
        skipSpacesAndComment()
        return pos >= text.length
    }

    private fun skipSpacesAndComment() {
        while (pos < text.length && text[pos] == ' ') pos++
        if (pos > 0 && pos < text.length && text[pos] == '#' && text[pos - 1] == ' ') {
            pos = text.length
        }
    }

    fun parseValue(): SubYaml? {
        skipSpacesAndComment()
        if (pos >= text.length) return SubYaml.Scalar("")
        return when (text[pos]) {
            '{' -> parseFlowMap()
            '[' -> parseFlowSeq()
            '"', '\'' -> parseQuoted()?.let { SubYaml.Scalar(it, forceString = true) }
            else -> parsePlain()
        }
    }

    private fun parseFlowMap(): SubYaml? {
        pos++ // {
        val fields = LinkedHashMap<String, SubYaml>()
        while (true) {
            skipSpacesAndComment()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return SubYaml.Mapping(fields)
            }
            val key = when {
                pos < text.length && (text[pos] == '"' || text[pos] == '\'') ->
                    parseQuoted() ?: return null
                else -> {
                    val start = pos
                    while (pos < text.length && text[pos] != ':' &&
                        text[pos] != ',' && text[pos] != '}'
                    ) {
                        pos++
                    }
                    text.substring(start, pos).trim()
                }
            }
            skipSpacesAndComment()
            if (pos >= text.length || text[pos] != ':') return null
            pos++
            val value = parseValue() ?: return null
            if (key.isNotEmpty() && key !in fields) fields[key] = value
            skipSpacesAndComment()
            when {
                pos < text.length && text[pos] == ',' -> pos++
                pos < text.length && text[pos] == '}' -> Unit
                else -> return null
            }
        }
    }

    private fun parseFlowSeq(): SubYaml? {
        pos++ // [
        val items = ArrayList<SubYaml>()
        while (true) {
            skipSpacesAndComment()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return SubYaml.Seq(items)
            }
            val value = parseValue() ?: return null
            items.add(value)
            skipSpacesAndComment()
            when {
                pos < text.length && text[pos] == ',' -> pos++
                pos < text.length && text[pos] == ']' -> Unit
                else -> return null
            }
        }
    }

    private fun parseQuoted(): String? {
        val quote = text[pos]
        pos++
        val sb = StringBuilder()
        while (pos < text.length) {
            val c = text[pos]
            when {
                quote == '"' && c == '\\' && pos + 1 < text.length -> {
                    val next = text[pos + 1]
                    sb.append(
                        when (next) {
                            'n' -> '\n'
                            't' -> '\t'
                            else -> next
                        },
                    )
                    pos += 2
                }
                c == quote -> {
                    if (quote == '\'' && pos + 1 < text.length &&
                        text[pos + 1] == '\''
                    ) {
                        sb.append('\'')
                        pos += 2
                    } else {
                        pos++
                        return sb.toString()
                    }
                }
                else -> {
                    sb.append(c)
                    pos++
                }
            }
        }
        return null
    }

    private fun parsePlain(): SubYaml {
        val start = pos
        while (pos < text.length && text[pos] != ',' && text[pos] != '}' &&
            text[pos] != ']'
        ) {
            pos++
        }
        var value = text.substring(start, pos).trim()
        val comment = value.indexOf(" #")
        if (comment >= 0) value = value.substring(0, comment).trim()
        return SubYaml.Scalar(value)
    }
}

private fun parseClashRawProxies(yaml: String): List<RawEntry> {
    val all = yamlLines(yaml)
    val start = all.indexOfFirst { it.indent == 0 && it.content.startsWith("proxies:") }
    if (start < 0) return emptyList()
    val rest = all[start].content.removePrefix("proxies:").trim()
    val section = ArrayList<YamlLine>()
    if (rest.isNotEmpty()) {
        // Flow-style proxies on one line: proxies: [{...}, {...}]
        val flow = FlowParser(rest).parseValue() as? SubYaml.Seq
            ?: return emptyList()
        return flow.items.mapNotNull { item ->
            val map = (item as? SubYaml.Mapping)?.fields ?: return@mapNotNull null
            clashRawEntry(map)
        }
    }
    for (i in start + 1 until all.size) {
        val line = all[i]
        if (line.indent == 0) break
        section.add(line)
    }
    if (section.isEmpty()) return emptyList()
    val parser = YamlSubsetParser(section.toMutableList())
    val root = parser.parseBlock(section.first().indent) as? SubYaml.Seq
        ?: return emptyList()
    return root.items.mapNotNull { item ->
        val map = (item as? SubYaml.Mapping)?.fields ?: return@mapNotNull null
        clashRawEntry(map)
    }
}

private fun clashRawEntry(fields: Map<String, SubYaml>): RawEntry? {
    fun scalar(key: String): String? =
        (fields[key] as? SubYaml.Scalar)?.value?.trim()
    val name = scalar("name")?.takeIf { it.isNotBlank() } ?: return null
    val protocol = normalizeSubLinkProtocol(scalar("type") ?: return null)
    if (protocol.isBlank()) return null
    // Same fingerprint inputs as parseClashNodes so display and raw
    // align node-for-node (protocol normalised only for hy2/ss
    // aliases, which the display parser reports verbatim — recompute
    // with the verbatim type for alignment).
    val verbatim = (scalar("type") ?: "").lowercase()
    val id = nodeFingerprint(
        listOf(name, verbatim, scalar("server") ?: "", scalar("port") ?: ""),
    )
    return RawEntry(id, name, buildRawProxy(fields))
}

// --- URI list raw proxies --------------------------------------------

private fun percentDecodeSub(text: String): String {
    if ('%' !in text) return text.replace('+', ' ')
    val bytes = ArrayList<Byte>()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '%' && i + 2 < text.length) {
            val hex = text.substring(i + 1, i + 3).toIntOrNull(16)
            if (hex != null) {
                bytes.add(hex.toByte())
                i += 3
                continue
            }
        }
        val encoded = c.toString().encodeToByteArray()
        for (b in encoded) bytes.add(b)
        i++
    }
    return decodeUtf8(ByteArray(bytes.size) { bytes[it] })
}

private fun parseQuery(query: String): Map<String, String> {
    if (query.isBlank()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
        if (pair.isBlank()) continue
        val key = percentDecodeSub(pair.substringBefore('='))
        val value = percentDecodeSub(pair.substringAfter('=', ""))
        if (key !in out) out[key] = value
    }
    return out
}

/** Split host:port honouring [ipv6]:port. */
private fun splitHostPort(authority: String): Pair<String, Int>? {
    val host: String
    val portText: String
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close < 0) return null
        host = authority.substring(1, close)
        val rest = authority.substring(close + 1)
        if (!rest.startsWith(":")) return null
        portText = rest.substring(1)
    } else {
        val colon = authority.lastIndexOf(':')
        if (colon <= 0) return null
        host = authority.substring(0, colon)
        portText = authority.substring(colon + 1)
    }
    val port = portText.toIntOrNull() ?: return null
    if (host.isBlank() || port !in 1..65535) return null
    return percentDecodeSub(host) to port
}

private fun str(value: String): SubYaml = SubYaml.Scalar(value, forceString = true)
private fun bool(value: Boolean): SubYaml = SubYaml.Scalar(value.toString())
private fun num(value: Int): SubYaml = SubYaml.Scalar(value.toString())

private fun transportOpts(
    fields: MutableMap<String, SubYaml>,
    network: String?,
    query: Map<String, String>,
    server: String,
) {
    when (network?.lowercase()) {
        "ws" -> {
            fields["network"] = str("ws")
            val headers = LinkedHashMap<String, SubYaml>()
            val host = query["host"] ?: server
            if (host.isNotBlank()) headers["Host"] = str(host)
            val opts = LinkedHashMap<String, SubYaml>()
            query["path"]?.let { opts["path"] = str(it) }
            if (headers.isNotEmpty()) opts["headers"] = SubYaml.Mapping(headers)
            query["maxEarlyData"]?.toIntOrNull()?.let {
                opts["max-early-data"] = num(it)
            }
            query["earlyDataHeaderName"]?.let {
                opts["early-data-header-name"] = str(it)
            }
            if (opts.isNotEmpty()) fields["ws-opts"] = SubYaml.Mapping(opts)
        }
        "grpc" -> {
            fields["network"] = str("grpc")
            val service = query["serviceName"] ?: query["service-name"]
            if (!service.isNullOrBlank()) {
                fields["grpc-opts"] = SubYaml.Mapping(
                    mapOf("grpc-service-name" to str(service)),
                )
            }
        }
        "h2" -> {
            fields["network"] = str("h2")
            val opts = LinkedHashMap<String, SubYaml>()
            query["path"]?.let { opts["path"] = str(it) }
            query["host"]?.let {
                opts["host"] = SubYaml.Seq(listOf(str(it)))
            }
            if (opts.isNotEmpty()) fields["h2-opts"] = SubYaml.Mapping(opts)
        }
        "tcp", null, "" -> Unit
        else -> fields["network"] = str(network.lowercase())
    }
}

private fun tlsFields(
    fields: MutableMap<String, SubYaml>,
    query: Map<String, String>,
    defaultTls: Boolean,
) {
    val security = query["security"]?.lowercase()
    val tls = security == "tls" || security == "reality" ||
        query["tls"] == "1" || query["tls"]?.equals("true", true) == true ||
        (defaultTls && security != "none")
    if (tls) fields["tls"] = bool(true)
    val sni = query["sni"] ?: query["peer"] ?: query["servername"]
    if (!sni.isNullOrBlank()) fields["servername"] = str(sni)
    if (query["allowInsecure"] == "1" || query["insecure"] == "1" ||
        query["skip-cert-verify"] == "true"
    ) {
        fields["skip-cert-verify"] = bool(true)
    }
    query["fp"]?.let { fields["client-fingerprint"] = str(it) }
    query["alpn"]?.takeIf { it.isNotBlank() }?.let { alpn ->
        fields["alpn"] = SubYaml.Seq(
            percentDecodeSub(alpn).split(',').map { str(it.trim()) },
        )
    }
    if (security == "reality") {
        val opts = LinkedHashMap<String, SubYaml>()
        query["pbk"]?.let { opts["public-key"] = str(it) }
        query["sid"]?.let { opts["short-id"] = str(it) }
        if (opts.isNotEmpty()) fields["reality-opts"] = SubYaml.Mapping(opts)
    }
}

private fun uriRawEntry(line: String): RawEntry? {
    val schemeEnd = line.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = line.substring(0, schemeEnd).lowercase()
    val protocol = normalizeSubLinkProtocol(scheme)
    val fragment = percentDecodeSub(line.substringAfter('#', ""))
    val body = line.substring(schemeEnd + 3).substringBefore('#')
    val authorityForId = body.substringBefore('?').substringAfter('@')
    fun entry(name: String, fields: Map<String, SubYaml>): RawEntry? {
        if (name.isBlank()) return null
        val id = nodeFingerprint(listOf(name, scheme, authorityForId))
        return RawEntry(id, name, buildRawProxy(fields))
    }
    return when (protocol) {
        "vmess" -> {
            val jsonText = decodeBase64ToString(body.trim()) ?: return null
            val root = runCatching { Json.parse(jsonText) }.getOrNull() as? Map<*, *>
                ?: return null
            fun field(key: String): String? = when (val v = root[key]) {
                is String -> v.takeIf { it.isNotBlank() }
                is Number -> v.toLong().toString()
                else -> null
            }
            val name = fragment.takeIf { it.isNotBlank() }
                ?: field("ps") ?: return null
            val server = field("add") ?: return null
            val port = field("port")?.toIntOrNull() ?: return null
            val fields = LinkedHashMap<String, SubYaml>()
            fields["name"] = str(name)
            fields["type"] = str("vmess")
            fields["server"] = str(server)
            fields["port"] = num(port)
            field("id")?.let { fields["uuid"] = str(it) }
            fields["alterId"] = num(field("aid")?.toIntOrNull() ?: 0)
            fields["cipher"] = str(field("scy") ?: "auto")
            fields["udp"] = bool(true)
            val query = HashMap<String, String>()
            field("host")?.let { query["host"] = it }
            field("path")?.let { query["path"] = it }
            field("sni")?.let { query["sni"] = it }
            field("alpn")?.let { query["alpn"] = it }
            if (field("tls") == "tls") query["security"] = "tls"
            tlsFields(fields, query, defaultTls = false)
            transportOpts(fields, field("net"), query, server)
            // vmess id fingerprint cannot use the base64 authority
            // the display parser sees when the name comes from ps;
            // align on name/protocol/endpoint instead and let the
            // merge append it when display parsing dropped it.
            val id = if (fragment.isNotBlank()) {
                nodeFingerprint(listOf(name, scheme, authorityForId))
            } else {
                nodeFingerprint(listOf(name, scheme, "$server:$port"))
            }
            RawEntry(id, name, buildRawProxy(fields))
        }
        "ss", "vless", "trojan", "hysteria2", "tuic" -> {
            val query = parseQuery(body.substringAfter('?', ""))
            val main = body.substringBefore('?')
            val at = main.lastIndexOf('@')
            if (at < 0) return null
            val userInfo = main.substring(0, at)
            val (server, port) = splitHostPort(main.substring(at + 1)) ?: return null
            val name = fragment.takeIf { it.isNotBlank() }
                ?: "$server:$port"
            val fields = LinkedHashMap<String, SubYaml>()
            fields["name"] = str(name)
            fields["type"] = str(protocol)
            fields["server"] = str(server)
            fields["port"] = num(port)
            fields["udp"] = bool(true)
            when (protocol) {
                "ss" -> {
                    // SIP002: base64(method:password) or plain
                    // method:password (percent-encoded).
                    val decoded = if (':' in userInfo) {
                        percentDecodeSub(userInfo)
                    } else {
                        decodeBase64ToString(percentDecodeSub(userInfo))
                            ?: return null
                    }
                    val colon = decoded.indexOf(':')
                    if (colon <= 0) return null
                    fields["cipher"] = str(decoded.substring(0, colon))
                    fields["password"] = str(decoded.substring(colon + 1))
                    query["plugin"]?.let { plugin ->
                        val parts = plugin.split(';')
                        fields["plugin"] = str(parts.first())
                        val opts = LinkedHashMap<String, SubYaml>()
                        for (part in parts.drop(1)) {
                            val k = part.substringBefore('=')
                            val v = part.substringAfter('=', "")
                            if (k.isNotBlank()) {
                                opts[k] = if (v.isEmpty()) bool(true) else str(v)
                            }
                        }
                        if (opts.isNotEmpty()) {
                            fields["plugin-opts"] = SubYaml.Mapping(opts)
                        }
                    }
                }
                "vless" -> {
                    fields["uuid"] = str(percentDecodeSub(userInfo))
                    fields["encryption"] = str(query["encryption"] ?: "none")
                    query["flow"]?.takeIf { it.isNotBlank() }?.let {
                        fields["flow"] = str(it)
                    }
                    tlsFields(fields, query, defaultTls = false)
                    transportOpts(fields, query["type"], query, server)
                }
                "trojan" -> {
                    fields["password"] = str(percentDecodeSub(userInfo))
                    tlsFields(fields, query, defaultTls = true)
                    // Trojan carries SNI in `sni`, not servername.
                    (fields.remove("servername") as? SubYaml.Scalar)?.let {
                        fields["sni"] = it
                    }
                    transportOpts(fields, query["type"], query, server)
                }
                "hysteria2" -> {
                    fields["password"] = str(percentDecodeSub(userInfo))
                    query["obfs"]?.let { fields["obfs"] = str(it) }
                    query["obfs-password"]?.let { fields["obfs-password"] = str(it) }
                    query["mport"]?.let { fields["ports"] = str(it) }
                    tlsFields(fields, query, defaultTls = true)
                    (fields.remove("servername") as? SubYaml.Scalar)?.let {
                        fields["sni"] = it
                    }
                    fields.remove("tls")
                }
                "tuic" -> {
                    val decoded = percentDecodeSub(userInfo)
                    val colon = decoded.indexOf(':')
                    if (colon < 0) {
                        fields["uuid"] = str(decoded)
                    } else {
                        fields["uuid"] = str(decoded.substring(0, colon))
                        fields["password"] = str(decoded.substring(colon + 1))
                    }
                    query["congestion_control"]?.let {
                        fields["congestion-controller"] = str(it)
                    }
                    query["udp_relay_mode"]?.let {
                        fields["udp-relay-mode"] = str(it)
                    }
                    if (query["reduce_rtt"] == "1") fields["reduce-rtt"] = bool(true)
                    tlsFields(fields, query, defaultTls = true)
                    (fields.remove("servername") as? SubYaml.Scalar)?.let {
                        fields["sni"] = it
                    }
                    fields.remove("tls")
                    if ("alpn" !in fields) {
                        fields["alpn"] = SubYaml.Seq(listOf(str("h3")))
                    }
                }
            }
            entry(name, fields)
        }
        else -> {
            // Unknown scheme: keep the display row (unsupported)
            // when it has a name; no raw config is retained.
            if (fragment.isBlank()) {
                null
            } else {
                val id = nodeFingerprint(listOf(fragment, scheme, authorityForId))
                RawEntry(id, fragment, null)
            }
        }
    }
}

private fun parseUriRawProxies(text: String): List<RawEntry> =
    text.split('\n').mapNotNull { raw ->
        val line = raw.trim()
        if (line.isEmpty() || "://" !in line) null else uriRawEntry(line)
    }.take(512)

// --- local projection ------------------------------------------------

/** True when [host] is an IPv4/IPv6 literal (no DNS needed). */
fun isIpLiteral(host: String): Boolean {
    val h = host.trim().trim('[', ']')
    if (h.contains(':')) {
        return h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }
    val parts = h.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() && part.all(Char::isDigit) &&
            (part.toIntOrNull() ?: -1) in 0..255
    }
}

private val STRING_FIELDS = setOf(
    "name", "type", "server", "cipher", "password", "uuid", "flow",
    "servername", "sni", "network", "plugin", "encryption", "auth",
    "obfs", "obfs-password", "ports", "up", "down",
    "congestion-controller", "udp-relay-mode", "client-fingerprint",
    "fingerprint", "ip-version", "packet-encoding",
)

private fun yamlScalar(key: String, scalar: SubYaml.Scalar): String {
    val value = scalar.value
    val plainSafe = !scalar.forceString && key !in STRING_FIELDS && (
        value == "true" || value == "false" ||
            value.matches(Regex("-?\\d+")) ||
            value.matches(Regex("-?\\d+\\.\\d+"))
        )
    if (plainSafe) return value
    return "'" + value.replace("'", "''") + "'"
}

private fun emitYaml(
    sb: StringBuilder,
    key: String,
    value: SubYaml,
    indent: Int,
) {
    val pad = " ".repeat(indent)
    when (value) {
        is SubYaml.Scalar -> sb.append(pad).append(key).append(": ")
            .append(yamlScalar(key, value)).append('\n')
        is SubYaml.Seq -> {
            if (value.items.all { it is SubYaml.Scalar }) {
                sb.append(pad).append(key).append(": [")
                    .append(
                        value.items.joinToString(", ") {
                            yamlScalar(key, it as SubYaml.Scalar)
                        },
                    )
                    .append("]\n")
            } else {
                sb.append(pad).append(key).append(":\n")
                for (item in value.items) {
                    if (item is SubYaml.Scalar) {
                        sb.append(pad).append("  - ")
                            .append(yamlScalar(key, item)).append('\n')
                    }
                }
            }
        }
        is SubYaml.Mapping -> {
            sb.append(pad).append(key).append(":\n")
            for ((k, v) in value.fields) emitYaml(sb, k, v, indent + 2)
        }
    }
}

/**
 * Build the helper Projection JSON for one subscription node. The
 * client generates the whole single-node Mihomo config itself:
 * the proxy server is pinned to the already-resolved [endpointIp]
 * (the helper bypass route target), TLS SNI / WS Host keep the
 * original hostname, and no subscription-controlled top-level key
 * can appear. The helper re-validates every part of this shape on
 * the engine.startLocal channel.
 */
fun buildSubLinkProjection(
    raw: RawSubProxy,
    endpointIp: String,
    split: SplitSettings = SplitSettings.default(),
    killSwitch: Boolean = false,
): String {
    // Split routing applies exactly as in account mode: mode: rule
    // with explicit rules (global = MATCH,PROXY), never Mihomo's
    // native global selector. Throws SplitRoutingException on bad
    // rules, before anything reaches the helper.
    val splitProjection = projectToMihomo(split)
    val fields = LinkedHashMap<String, SubYaml>()
    val originalServer = raw.server
    val serverIsIp = isIpLiteral(originalServer)
    fields["name"] = str("FlyLinkSubNode")
    fields["type"] = str(raw.protocol)
    fields["server"] = str(endpointIp)
    fields["port"] = num(raw.port)
    for ((key, value) in raw.fields) {
        if (key in setOf("name", "type", "server", "port")) continue
        fields[key] = value
    }
    if (!serverIsIp) {
        // Preserve TLS identity / CDN routing that the original
        // hostname carried before pinning the server to its IP.
        val tlsOn = (fields["tls"] as? SubYaml.Scalar)?.value == "true" ||
            raw.protocol in setOf("trojan", "hysteria2", "tuic")
        if (tlsOn) {
            when (raw.protocol) {
                "vless", "vmess" -> if ("servername" !in fields && "sni" !in fields) {
                    fields["servername"] = str(originalServer)
                }
                "trojan", "hysteria2", "tuic" -> if ("sni" !in fields) {
                    val disableSni = (fields["disable-sni"] as? SubYaml.Scalar)
                        ?.value == "true"
                    if (!disableSni) fields["sni"] = str(originalServer)
                }
            }
        }
        val wsOpts = (fields["ws-opts"] as? SubYaml.Mapping)?.fields
        if (wsOpts != null) {
            val headers = (wsOpts["headers"] as? SubYaml.Mapping)?.fields
            if (headers == null || headers.keys.none { it.equals("Host", true) }) {
                val newHeaders = LinkedHashMap<String, SubYaml>()
                headers?.let { newHeaders.putAll(it) }
                newHeaders["Host"] = str(originalServer)
                val newOpts = LinkedHashMap<String, SubYaml>()
                newOpts.putAll(wsOpts)
                newOpts["headers"] = SubYaml.Mapping(newHeaders)
                fields["ws-opts"] = SubYaml.Mapping(newOpts)
            }
        }
    }
    val yaml = StringBuilder()
    yaml.append("mode: rule\n")
    if (splitProjection.requiresProcessLookup) {
        yaml.append("find-process-mode: always\n")
    }
    yaml.append("log-level: warning\n")
    yaml.append("ipv6: false\n")
    yaml.append("tun:\n")
    yaml.append("  enable: true\n")
    yaml.append("  device: FlyLinkTun\n")
    yaml.append("  stack: mixed\n")
    yaml.append("  auto-route: false\n")
    yaml.append("  auto-detect-interface: false\n")
    yaml.append("  dns-hijack: ['any:53', 'tcp://any:53']\n")
    yaml.append("  strict-route: false\n")
    yaml.append("  mtu: 1400\n")
    yaml.append("dns:\n")
    yaml.append("  enable: true\n")
    yaml.append("  ipv6: false\n")
    yaml.append("  enhanced-mode: fake-ip\n")
    yaml.append("  fake-ip-range: 198.18.0.1/16\n")
    // Backend parity (#1185): see SubLinkLocal.cs.
    yaml.append("  respect-rules: true\n")
    yaml.append("  proxy-server-nameserver:\n")
    yaml.append("    - 'https://223.5.5.5/dns-query#DIRECT'\n")
    yaml.append("    - '119.29.29.29#DIRECT'\n")
    yaml.append("  default-nameserver: ['1.1.1.1', '8.8.8.8']\n")
    yaml.append("  nameserver: ['https://1.1.1.1/dns-query', 'https://8.8.8.8/dns-query']\n")
    // Backend-projection parity (A2/B5): see SubLinkLocal.cs.
    yaml.append("  direct-nameserver: ['223.5.5.5', '119.29.29.29']\n")
    yaml.append("  direct-nameserver-follow-policy: true\n")
    yaml.append("  fake-ip-filter:\n")
    yaml.append("    - '+.lan'\n")
    yaml.append("    - '+.local'\n")
    yaml.append("    - '+.home.arpa'\n")
    yaml.append("  nameserver-policy:\n")
    yaml.append("    '+.lan':\n")
    yaml.append("      - rcode://success\n")
    yaml.append("    '+.local':\n")
    yaml.append("      - rcode://success\n")
    yaml.append("    '+.home.arpa':\n")
    yaml.append("      - rcode://success\n")
    yaml.append("sniffer:\n")
    yaml.append("  enable: true\n")
    yaml.append("  parse-pure-ip: true\n")
    yaml.append("  force-dns-mapping: true\n")
    yaml.append("  override-destination: true\n")
    yaml.append("  skip-dst-address: [127.0.0.0/8, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16, 100.64.0.0/10, 224.0.0.0/4]\n")
    yaml.append("  sniff:\n")
    yaml.append("    HTTP:\n")
    yaml.append("      ports: [80, 8080-8880]\n")
    yaml.append("    TLS:\n")
    yaml.append("      ports: [443, 8443]\n")
    yaml.append("    QUIC:\n")
    yaml.append("      ports: [443, 8443]\n")
    yaml.append("proxies:\n")
    // Single proxy, indented as a list item mapping.
    val proxyYaml = StringBuilder()
    for ((key, value) in fields) emitYaml(proxyYaml, key, value, 4)
    val proxyLines = proxyYaml.toString().trimEnd('\n').split('\n')
    proxyLines.forEachIndexed { i, line ->
        if (i == 0) {
            yaml.append("  - ").append(line.trimStart()).append('\n')
        } else {
            yaml.append(line).append('\n')
        }
    }
    yaml.append("proxy-groups:\n")
    yaml.append("  - name: PROXY\n")
    yaml.append("    type: select\n")
    yaml.append("    proxies: ['FlyLinkSubNode']\n")
    yaml.append("rules:\n")
    for (rule in splitProjection.rules) {
        yaml.append("  - \"").append(rule).append("\"\n")
    }
    return Json.encode(
        mapOf(
            "version" to 1L,
            "endpoint" to endpointIp,
            "dns" to listOf("1.1.1.1", "8.8.8.8"),
            "tun" to mapOf(
                "name" to "FlyLinkTun",
                "mode" to "engine",
                "address4" to "172.19.0.1/30",
                "mtu" to 1400L,
            ),
            "killSwitch" to killSwitch,
            "allowLan" to false,
            "splitMode" to split.mode.wireName,
            "engineConfig" to yaml.toString(),
        ),
    )
}

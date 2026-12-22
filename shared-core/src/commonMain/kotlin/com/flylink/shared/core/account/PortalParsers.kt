package com.flylink.shared.core.account

import com.flylink.shared.core.ipc.Json

/**
 * Pure parsers for the formal read surface + subscription artifact.
 * Every function fails soft to an honest empty/unknown value; none of
 * them invents plans, usage or nodes. Shapes mirror Portal
 * (user-portal-http fetchCurrentState) and Android (FormalBackend).
 */

private fun Map<*, *>.str(key: String): String? =
    (this[key] as? String)?.takeIf { it.isNotBlank() }

private fun Map<*, *>.long(key: String): Long? =
    (this[key] as? Number)?.toLong()

private fun parseRoot(body: String): Map<*, *>? =
    runCatching { Json.parse(body) }.getOrNull() as? Map<*, *>

/** GET /api/read/v1/me -> account id when the bound account is active. */
fun parseMeAccountId(body: String): String? {
    val account = parseRoot(body)?.get("account") as? Map<*, *> ?: return null
    if (account.str("status") != "active") return null
    return account.str("id")
}

/**
 * GET /api/read/v1/me/entitlements + GET /api/read/v1/me/usage.
 * Picks the entitlement Portal would call current: an active one inside
 * its validity window (latest validUntil wins); otherwise the most
 * recent entitlement so expired/disabled states render honestly.
 */
fun parseSubscription(
    entitlementsBody: String,
    usageBody: String?,
    nowEpochMs: Long,
): SubscriptionSnapshot {
    // Malformed body / missing field is UNKNOWN, never confirmed NONE:
    // telling a paying user "暂无套餐" invites a duplicate purchase.
    val rawRows = parseRoot(entitlementsBody)?.get("entitlements") as? List<*>
        ?: return SubscriptionSnapshot.UNKNOWN
    if (rawRows.isEmpty()) return SubscriptionSnapshot.NONE
    val rows = rawRows.mapNotNull { it as? Map<*, *> }
    if (rows.isEmpty()) return SubscriptionSnapshot.UNKNOWN

    val usageByEntitlement = HashMap<String, Map<*, *>>()
    val usageRows = usageBody?.let { parseRoot(it)?.get("usage") as? List<*> }
    usageRows?.forEach { row ->
        val map = row as? Map<*, *> ?: return@forEach
        map.str("entitlementId")?.let { usageByEntitlement[it] = map }
    }

    fun validUntil(row: Map<*, *>): Long =
        row.str("validUntil")?.let { parseIso8601ToEpochMs(it) } ?: Long.MIN_VALUE

    val current = rows
        .filter { row ->
            val from = row.str("validFrom")?.let { parseIso8601ToEpochMs(it) }
            row.str("status") == "active" &&
                (from == null || nowEpochMs >= from) &&
                nowEpochMs < validUntil(row)
        }
        .maxByOrNull { validUntil(it) }
    val row = current ?: rows.maxByOrNull { validUntil(it) }
        ?: return SubscriptionSnapshot.UNKNOWN

    val planId = row.str("plan")
    val fromMs = row.str("validFrom")?.let { parseIso8601ToEpochMs(it) }
    val untilMs = row.str("validUntil")?.let { parseIso8601ToEpochMs(it) }
    val limit = row.long("trafficLimitBytes")?.coerceAtLeast(0)
    val unlimited = limit == 0L
    val usage = row.str("id")?.let { usageByEntitlement[it] }
    val used = usage?.long("totalBytes")?.coerceAtLeast(0)
    val remaining = when {
        unlimited || limit == null || used == null -> null
        else -> (limit - used).coerceAtLeast(0)
    }
    val state = when {
        // Missing identity fields: cannot confirm any plan state.
        planId == null || row.str("status") == null -> PlanState.UNKNOWN
        // Explicit but unparseable validity dates:待确认, never ACTIVE.
        (row.str("validUntil") != null && untilMs == null) ||
            (row.str("validFrom") != null && fromMs == null) ->
            PlanState.UNKNOWN
        untilMs != null && nowEpochMs >= untilMs -> PlanState.EXPIRED
        fromMs != null && nowEpochMs < fromMs -> PlanState.NOT_YET_ACTIVE
        row.str("status") != "active" -> PlanState.DISABLED
        !unlimited && limit != null && limit > 0 && used != null && used >= limit ->
            PlanState.EXHAUSTED
        else -> PlanState.ACTIVE
    }
    return SubscriptionSnapshot(
        planId = planId,
        // Server-provided display name wins; otherwise Portal's label
        // mapping (unknown internal ids never render raw).
        planLabel = row.str("planLabel")?.takeIf { it != planId }
            ?: planId?.let { planLabel(it) },
        state = state,
        totalBytes = if (unlimited) null else limit,
        unlimited = unlimited,
        usedBytes = used,
        remainingBytes = remaining,
        validFromEpochMs = fromMs,
        validUntilEpochMs = untilMs,
        usageUpdatedAtEpochMs = usage?.str("lastObservedAt")
            ?.let { parseIso8601ToEpochMs(it) },
        maxDevices = row.long("maxDevices")?.toInt(),
    )
}

/** Result of reading GET /api/read/v1/me/subscription/requests. */
data class SubscriptionDelivery(
    /** Stored artifact URL when a live row carries one (never logged). */
    val subscriptionUrl: String?,
    /** Plan hint for POST subscription/generate when no URL exists yet. */
    val generatePlanId: String?,
)

private val KNOWN_PLAN_IDS = setOf("trial", "monthly", "monthly_basic", "monthly_plus", "yearly")

/**
 * Mirrors Android FormalBackend.eligibleRequests: delivered/issued rows
 * inside their validity window, newest validUntil first — taking the
 * first stored URL would resurrect an expired/superseded link.
 */
fun parseSubscriptionDelivery(body: String, nowEpochMs: Long): SubscriptionDelivery {
    val items = (parseRoot(body)?.get("items") as? List<*>)
        ?.mapNotNull { it as? Map<*, *> }
        ?: return SubscriptionDelivery(null, null)
    fun until(row: Map<*, *>): Long? =
        (row.str("validUntil") ?: row.str("expiresAt"))
            ?.let { parseIso8601ToEpochMs(it) }
    val eligible = items.filter { row ->
        val status = row.str("status")
        if (status != null && status !in setOf("delivered", "issued")) return@filter false
        val from = row.str("validFrom")?.let { parseIso8601ToEpochMs(it) }
        if (from != null && from > nowEpochMs) return@filter false
        val end = until(row)
        if (end != null && end <= nowEpochMs) return@filter false
        true
    }.sortedWith(
        compareByDescending<Map<*, *>> { until(it) ?: Long.MIN_VALUE }
            .thenByDescending { it.str("updatedAt") ?: "" },
    )
    val url = eligible.firstNotNullOfOrNull { it.str("subscriptionUrl") }
    val plan = (eligible + items).firstNotNullOfOrNull {
        it.str("plan")?.takeIf { p -> p in KNOWN_PLAN_IDS }
    }
    return SubscriptionDelivery(url, plan)
}

/** Protocols the desktop engine line supports (Android supportedTypes). */
val SUPPORTED_NODE_PROTOCOLS = setOf("ss", "vless", "hysteria2", "tuic")

// Provider notices shaped like nodes ("剩余流量：…"); never selectable.
// Same conservative keyword+colon rule as Android SafeProxyConfig.
private val INFO_NODE_NAME = Regex(
    "(?:剩余流量|已用流量|总流量|流量|套餐到期|到期时间|过期时间|到期|官网|网址|客服|重置)\\s*[:：]|" +
        "(?i)\\b(?:remaining\\s+traffic|traffic|expire|expiry|expiration|website)\\s*[:：]",
)

fun isInfoNodeName(name: String): Boolean = INFO_NODE_NAME.containsMatchIn(name)

/** FNV-1a 64 fingerprint; identity only, not a security primitive. */
internal fun nodeFingerprint(parts: List<String>): String {
    var hash = 0xcbf29ce484222325uL
    val prime = 0x100000001b3uL
    for (part in parts) {
        for (ch in part) {
            hash = hash xor ch.code.toULong()
            hash *= prime
        }
        hash = hash xor 0x1fuL
        hash *= prime
    }
    return "node-" + hash.toString(16).padStart(16, '0')
}

private fun unquoteYamlScalar(raw: String): String {
    var v = raw.trim()
    // Strip a trailing comment on unquoted scalars.
    if (!v.startsWith("\"") && !v.startsWith("'")) {
        val hash = v.indexOf(" #")
        if (hash >= 0) v = v.substring(0, hash).trim()
    }
    if (v.length >= 2 && v.first() == '"' && v.last() == '"') {
        return v.substring(1, v.length - 1)
            .replace("\\\"", "\"").replace("\\\\", "\\")
    }
    if (v.length >= 2 && v.first() == '\'' && v.last() == '\'') {
        return v.substring(1, v.length - 1).replace("''", "'")
    }
    return v
}

/**
 * Artifact fields the display model may read. The id-shaped keys are
 * the stable server id when a future artifact carries one (preferred
 * as the Grant node_id, see NodeItem.grantNodeId); credentials and
 * every other key stay unread.
 */
private val NODE_ARTIFACT_FIELDS = setOf(
    "name", "type", "server", "port",
    "id", "node-id", "node_id", "x-flylink-node-id",
)

private fun explicitNodeId(fields: Map<String, String>): String? =
    listOf("x-flylink-node-id", "node-id", "node_id", "id")
        .firstNotNullOfOrNull { fields[it]?.takeIf { v -> v.isNotBlank() } }

private fun flowMapFields(text: String): Map<String, String> {
    // {name: X, type: vless, server: h, port: 443, ...} — split on
    // commas that are not inside quotes; nested flow maps are skipped
    // by only keeping the four display fields.
    val out = HashMap<String, String>()
    var depth = 0
    var inSingle = false
    var inDouble = false
    var start = 0
    fun emit(end: Int) {
        val part = text.substring(start, end)
        val colon = part.indexOf(':')
        if (colon > 0) {
            val key = part.substring(0, colon).trim().trim('"', '\'')
            if (key in NODE_ARTIFACT_FIELDS) {
                out[key] = unquoteYamlScalar(part.substring(colon + 1))
            }
        }
    }
    for (i in text.indices) {
        val c = text[i]
        when {
            inSingle -> if (c == '\'') inSingle = false
            inDouble -> if (c == '"' && (i == 0 || text[i - 1] != '\\')) inDouble = false
            c == '\'' -> inSingle = true
            c == '"' -> inDouble = true
            c == '{' || c == '[' -> depth++
            c == '}' || c == ']' -> depth--
            c == ',' && depth == 0 -> { emit(i); start = i + 1 }
        }
    }
    emit(text.length)
    return out
}

/**
 * One node's dial endpoint (protocol/server/port) for the latency
 * probe (Yi 2026-12-22). Memory only: never persisted, never logged,
 * never shown, never sent anywhere except the direct probe to the
 * node itself. Credentials are not part of it; the display model
 * ([NodeItem]) still carries no server/port.
 */
class NodeEndpoint(
    val protocol: String,
    val server: String,
    val port: Int,
) {
    override fun toString(): String =
        "NodeEndpoint(protocol=$protocol, server=[REDACTED], port=$port)"
}

/** Display nodes plus their probe endpoints, keyed by node id. */
class SubscriptionNodes(
    val nodes: List<NodeItem>,
    val endpointsByNodeId: Map<String, NodeEndpoint>,
)

private fun endpointOf(
    protocol: String,
    server: String?,
    portRaw: String?,
): NodeEndpoint? {
    val host = server?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val port = portRaw?.trim()?.toIntOrNull()
        ?.takeIf { it in 1..65535 } ?: return null
    return NodeEndpoint(protocol, host, port)
}

/**
 * Extract display nodes from a Clash YAML subscription artifact
 * (`proxies:` list, block or flow style). Only name/type/server/port (plus an explicit stable
 * node id when present) are read; credentials in the artifact never enter the display model
 * or the fingerprint beyond endpoint identity. Returns empty when the
 * artifact has no recognisable proxies — callers surface that honestly
 * instead of showing example nodes.
 */
fun parseClashNodes(yaml: String): List<NodeItem> =
    parseClashNodesWithEndpoints(yaml).nodes

fun parseClashNodesWithEndpoints(yaml: String): SubscriptionNodes {
    if (yaml.length > 4_000_000) {
        return SubscriptionNodes(emptyList(), emptyMap())
    }
    val lines = yaml.split('\n')
    val nodes = ArrayList<NodeItem>()
    val endpoints = LinkedHashMap<String, NodeEndpoint>()
    var inProxies = false
    var current: MutableMap<String, String>? = null
    var childIndent: Int? = null

    fun flush() {
        val fields = current ?: return
        current = null
        val name = fields["name"]?.takeIf { it.isNotBlank() } ?: return
        val protocol = (fields["type"] ?: "").lowercase()
        if (protocol.isBlank()) return
        val node = NodeItem(
            id = nodeFingerprint(
                listOf(name, protocol, fields["server"] ?: "", fields["port"] ?: ""),
            ),
            name = name.take(128),
            protocol = protocol,
            supported = protocol in SUPPORTED_NODE_PROTOCOLS,
            info = isInfoNodeName(name),
            // Wire node_id from the FULL name (display truncates at
            // 128) or the explicit stable id; never the fingerprint.
            grantNodeId = grantNodeIdFor(explicitNodeId(fields), name),
        )
        nodes += node
        endpointOf(protocol, fields["server"], fields["port"])?.let {
            if (node.id !in endpoints) endpoints[node.id] = it
        }
    }

    for (rawLine in lines) {
        val line = rawLine.trimEnd('\r')
        if (line.isBlank() || line.trimStart().startsWith("#")) continue
        val indent = line.length - line.trimStart().length
        val trimmed = line.trim()
        if (indent == 0) {
            if (trimmed.startsWith("proxies:")) {
                val rest = trimmed.removePrefix("proxies:").trim()
                inProxies = true
                if (rest.startsWith("[") && rest.endsWith("]")) {
                    // Single-line flow list is not produced by the server;
                    // treat as unrecognised rather than guessing.
                    inProxies = false
                }
                continue
            }
            if (inProxies) { flush(); inProxies = false }
            continue
        }
        if (!inProxies) continue
        if (trimmed.startsWith("- ") || trimmed == "-") {
            flush()
            if (nodes.size >= 512) break
            current = HashMap()
            childIndent = null
            val rest = trimmed.removePrefix("-").trim()
            when {
                rest.startsWith("{") && rest.endsWith("}") ->
                    current!!.putAll(flowMapFields(rest.substring(1, rest.length - 1)))
                rest.contains(':') -> {
                    val key = rest.substringBefore(':').trim()
                    if (key in NODE_ARTIFACT_FIELDS) {
                        current!![key] = unquoteYamlScalar(rest.substringAfter(':'))
                    }
                }
            }
            continue
        }
        val fields = current ?: continue
        // Only direct child keys of the proxy item: the first key
        // line after the dash fixes the child indent, and deeper
        // nested option maps (reality-opts, ws-opts, ...) are ignored
        // so a nested "id" can never pose as the stable node id.
        if (childIndent == null) childIndent = indent
        if (indent != childIndent) continue
        val colon = trimmed.indexOf(':')
        if (colon > 0) {
            val key = trimmed.substring(0, colon).trim()
            if (key in NODE_ARTIFACT_FIELDS && key !in fields) {
                fields[key] = unquoteYamlScalar(trimmed.substring(colon + 1))
            }
        }
    }
    flush()
    // De-duplicate identical fingerprints, keep server order.
    val seen = HashSet<String>()
    val deduped = nodes.filter { seen.add(it.id) }
    return SubscriptionNodes(
        deduped,
        endpoints.filterKeys { id -> deduped.any { it.id == id } },
    )
}

/**
 * Fallback for URI-list artifacts (ss://, vless://, …#name). The server
 * issues Clash YAML for clientTarget=clash; this only recognises the
 * display name/protocol, never the credential material in the URI.
 */
fun parseUriListNodes(text: String): List<NodeItem> =
    parseUriListNodesWithEndpoints(text).nodes

fun parseUriListNodesWithEndpoints(text: String): SubscriptionNodes {
    if (text.length > 4_000_000) {
        return SubscriptionNodes(emptyList(), emptyMap())
    }
    val nodes = ArrayList<NodeItem>()
    val endpoints = LinkedHashMap<String, NodeEndpoint>()
    for (raw in text.split('\n')) {
        val line = raw.trim()
        val schemeEnd = line.indexOf("://")
        if (schemeEnd <= 0) continue
        val protocol = line.substring(0, schemeEnd).lowercase()
        if (!protocol.matches(Regex("[a-z0-9-]{1,24}"))) continue
        val fragment = line.substringAfter('#', "")
        val name = percentDecode(fragment).takeIf { it.isNotBlank() } ?: continue
        val authority = line.substring(schemeEnd + 3).substringBefore('#')
            .substringBefore('?').substringAfter('@')
        val node = NodeItem(
            id = nodeFingerprint(listOf(name, protocol, authority)),
            name = name.take(128),
            protocol = protocol,
            supported = protocol in SUPPORTED_NODE_PROTOCOLS,
            info = isInfoNodeName(name),
            grantNodeId = grantNodeIdFor(null, name),
        )
        nodes += node
        // Authority is host:port (bracketed IPv6 allowed); a missing
        // or unparsable port means no probe endpoint, never a guess.
        val hostPort = authority.substringBefore('/')
        val (host, portRaw) = if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close > 0) {
                hostPort.substring(1, close) to
                    hostPort.substring(close + 1).removePrefix(":")
            } else {
                hostPort to ""
            }
        } else {
            hostPort.substringBeforeLast(':', "") to
                hostPort.substringAfterLast(':', "")
        }
        endpointOf(protocol, host, portRaw)?.let {
            if (node.id !in endpoints) endpoints[node.id] = it
        }
        if (nodes.size >= 512) break
    }
    val seen = HashSet<String>()
    val deduped = nodes.filter { seen.add(it.id) }
    return SubscriptionNodes(
        deduped,
        endpoints.filterKeys { id -> deduped.any { it.id == id } },
    )
}

fun parseSubscriptionNodes(artifact: String): List<NodeItem> =
    parseSubscriptionNodesWithEndpoints(artifact).nodes

fun parseSubscriptionNodesWithEndpoints(
    artifact: String,
): SubscriptionNodes {
    val clash = parseClashNodesWithEndpoints(artifact)
    if (clash.nodes.isNotEmpty()) return clash
    return parseUriListNodesWithEndpoints(artifact)
}

private fun percentDecode(text: String): String {
    if ('%' !in text) return text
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
        // Encode the char as UTF-8 manually (common code, no charset API).
        val code = c.code
        when {
            code < 0x80 -> bytes.add(code.toByte())
            code < 0x800 -> {
                bytes.add((0xC0 or (code shr 6)).toByte())
                bytes.add((0x80 or (code and 0x3F)).toByte())
            }
            else -> {
                bytes.add((0xE0 or (code shr 12)).toByte())
                bytes.add((0x80 or ((code shr 6) and 0x3F)).toByte())
                bytes.add((0x80 or (code and 0x3F)).toByte())
            }
        }
        i++
    }
    return decodeUtf8(bytes.toByteArray())
}

private fun ByteArrayListToArray(list: ArrayList<Byte>): ByteArray =
    ByteArray(list.size) { list[it] }

private fun ArrayList<Byte>.toByteArray(): ByteArray = ByteArrayListToArray(this)

internal fun decodeUtf8(bytes: ByteArray): String {
    val sb = StringBuilder()
    var i = 0
    while (i < bytes.size) {
        val b = bytes[i].toInt() and 0xFF
        when {
            b < 0x80 -> { sb.append(b.toChar()); i += 1 }
            b and 0xE0 == 0xC0 && i + 1 < bytes.size -> {
                val cp = ((b and 0x1F) shl 6) or (bytes[i + 1].toInt() and 0x3F)
                sb.append(cp.toChar()); i += 2
            }
            b and 0xF0 == 0xE0 && i + 2 < bytes.size -> {
                val cp = ((b and 0x0F) shl 12) or
                    ((bytes[i + 1].toInt() and 0x3F) shl 6) or
                    (bytes[i + 2].toInt() and 0x3F)
                sb.append(cp.toChar()); i += 3
            }
            b and 0xF8 == 0xF0 && i + 3 < bytes.size -> {
                var cp = ((b and 0x07) shl 18) or
                    ((bytes[i + 1].toInt() and 0x3F) shl 12) or
                    ((bytes[i + 2].toInt() and 0x3F) shl 6) or
                    (bytes[i + 3].toInt() and 0x3F)
                cp -= 0x10000
                sb.append((0xD800 + (cp shr 10)).toChar())
                sb.append((0xDC00 + (cp and 0x3FF)).toChar())
                i += 4
            }
            else -> { sb.append('�'); i += 1 }
        }
    }
    return sb.toString()
}

/** ISO-8601 UTC instant (…Z, optional fractional seconds / offset) -> epoch ms. */
fun parseIso8601ToEpochMs(text: String): Long? {
    val m = Regex(
        """^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:?\d{2})?$""",
    ).matchEntire(text.trim()) ?: return null
    val (y, mo, d, h, mi, s, frac, zone) = m.destructured
    val year = y.toInt(); val month = mo.toInt(); val day = d.toInt()
    val hour = h.toInt(); val minute = mi.toInt(); val second = s.toInt()
    if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) {
        return null
    }
    val days = daysFromCivil(year, month, day)
    var ms = (((days * 24 + hour) * 60 + minute) * 60 + second) * 1000L
    if (frac.isNotEmpty()) {
        ms += frac.padEnd(3, '0').substring(0, 3).toLong()
    }
    if (zone.isNotEmpty() && zone != "Z") {
        val sign = if (zone[0] == '-') -1 else 1
        val digits = zone.substring(1).replace(":", "")
        val offsetMinutes = digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()
        ms -= sign * offsetMinutes * 60_000L
    }
    return ms
}

private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
    val y = if (m <= 2) y0 - 1 else y0
    val era = if (y >= 0) y else y - 399
    val eraDiv = era / 400
    val yoe = y - eraDiv * 400
    val mp = if (m > 2) m - 3 else m + 9
    val doy = (153 * mp + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return eraDiv * 146097L + doe - 719468L
}

/** yyyy-MM-dd in UTC for validity display; null stays an honest dash. */
fun formatDateUtc(epochMs: Long?): String {
    if (epochMs == null) return "—"
    val days = floorDiv(epochMs, 86_400_000L)
    // civil-from-days (Howard Hinnant's algorithm)
    val z = days + 719468
    val era = floorDiv(z, 146097)
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    val year = if (m <= 2) y + 1 else y
    fun pad(v: Long, w: Int) = v.toString().padStart(w, '0')
    return "${pad(year, 4)}-${pad(m, 2)}-${pad(d, 2)}"
}

private fun floorDiv(a: Long, b: Long): Long {
    var q = a / b
    if ((a % b != 0L) && ((a < 0) != (b < 0))) q--
    return q
}

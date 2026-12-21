package com.flylink.shared.core.routing

/**
 * Normalization and validation for split-routing rules. Rule values
 * eventually land inside a Mihomo YAML document, so validation is
 * also the injection boundary: anything that could break out of a
 * single `TYPE,value,TARGET` rule line (commas, quotes, whitespace,
 * control characters, YAML anchors) is rejected here, before any
 * projection is built. The Windows helper re-checks rule lines on
 * receipt (windows/helper/internal/routing) because the privileged
 * side must not trust the client.
 */

/** One validation problem, tied to a rule (or to the settings as a whole). */
data class RuleIssue(
    val ruleId: String?,
    val code: String,
    val message: String,
)

/** Thrown when settings cannot be evaluated/projected/decoded. */
class SplitRoutingException(
    val issues: List<RuleIssue>,
) : IllegalArgumentException(
    issues.joinToString("; ") { "${it.code}: ${it.message}" },
) {
    constructor(code: String, message: String) :
        this(listOf(RuleIssue(null, code, message)))
}

object SplitRoutingLimits {
    const val MAX_RULES = 200
    const val MAX_LABEL_CHARS = 64
    const val MAX_VALUE_CHARS = 253
    const val MAX_SETTINGS_JSON_BYTES = 256 * 1024
}

private val ID_SHAPE = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
private val DOMAIN_LABEL = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
private val GEOSITE_SHAPE = Regex("^!?[a-z0-9][a-z0-9_-]{0,63}$")

/**
 * Returns a copy with every rule value in canonical form: domains
 * lower-cased with `*.`/`.` prefixes and trailing dots stripped,
 * CIDRs reduced to their network address, country codes upper-cased,
 * keywords/process names trimmed. Unparseable values are left
 * trimmed-but-unchanged so [validateSplitSettings] can report them
 * against the user's own text.
 */
fun normalizeSplitSettings(settings: SplitSettings): SplitSettings =
    settings.copy(rules = settings.rules.map { it.copy(value = normalizeRuleValue(it.type, it.value)) })

fun normalizeRuleValue(type: RuleMatchType, raw: String): String {
    val v = raw.trim()
    return when (type) {
        RuleMatchType.DOMAIN, RuleMatchType.DOMAIN_SUFFIX -> v
            .lowercase()
            .removePrefix("*.")
            .removePrefix(".")
            .removeSuffix(".")
        RuleMatchType.DOMAIN_KEYWORD -> v.lowercase()
        RuleMatchType.IP_CIDR -> parseCidr(v)?.toString() ?: v
        RuleMatchType.GEOIP -> v.uppercase()
        RuleMatchType.GEOSITE -> v.lowercase()
        RuleMatchType.PROCESS_NAME -> v
    }
}

/**
 * Validates (normalized) settings and returns every problem found;
 * an empty list means the settings are projectable. Disabled rules
 * are validated too — the editor needs the feedback — but
 * projection/evaluation only fail on enabled-rule issues, so a
 * broken disabled rule never blocks a connect.
 */
fun validateSplitSettings(settings: SplitSettings): List<RuleIssue> {
    val normalized = normalizeSplitSettings(settings)
    val issues = mutableListOf<RuleIssue>()
    if (normalized.rules.size > SplitRoutingLimits.MAX_RULES) {
        issues += RuleIssue(
            null, "TOO_MANY_RULES",
            "at most ${SplitRoutingLimits.MAX_RULES} rules, got ${normalized.rules.size}",
        )
    }
    val seenIds = mutableSetOf<String>()
    val seenMatches = mutableMapOf<String, String>()
    for (rule in normalized.rules) {
        if (!ID_SHAPE.matches(rule.id)) {
            issues += RuleIssue(rule.id, "RULE_ID_INVALID", "rule id must be a lowercase slug: '${rule.id}'")
        } else if (!seenIds.add(rule.id)) {
            issues += RuleIssue(rule.id, "RULE_ID_DUPLICATE", "duplicate rule id '${rule.id}'")
        }
        if (rule.label.isBlank() || rule.label.length > SplitRoutingLimits.MAX_LABEL_CHARS ||
            rule.label.any { it.isISOControl() }
        ) {
            issues += RuleIssue(rule.id, "RULE_LABEL_INVALID", "label must be 1-${SplitRoutingLimits.MAX_LABEL_CHARS} visible characters")
        }
        validateRuleValue(rule)?.let { issues += it }
        if (rule.enabled) {
            val key = "${rule.type.wireName}|${rule.value.lowercase()}"
            val first = seenMatches.put(key, rule.id)
            if (first != null) {
                issues += RuleIssue(
                    rule.id, "RULE_DUPLICATE",
                    "same match as rule '$first'; first match wins, this rule can never fire",
                )
            }
        }
    }
    return issues
}

private fun validateRuleValue(rule: SplitRule): RuleIssue? {
    val v = rule.value
    fun bad(code: String, msg: String) = RuleIssue(rule.id, code, msg)
    if (v.isEmpty()) return bad("RULE_VALUE_EMPTY", "match value is empty")
    if (v.length > SplitRoutingLimits.MAX_VALUE_CHARS) {
        return bad("RULE_VALUE_TOO_LONG", "match value exceeds ${SplitRoutingLimits.MAX_VALUE_CHARS} characters")
    }
    // Injection boundary: no rule value may contain characters that
    // could split a Mihomo rule line or a YAML scalar.
    if (v.any { it.isISOControl() || it == ',' || it == '"' || it == '\'' || it == '#' }) {
        return bad("RULE_VALUE_INVALID", "match value contains a forbidden character")
    }
    return when (rule.type) {
        RuleMatchType.DOMAIN -> when {
            !isValidDomain(v) -> bad("DOMAIN_INVALID", "not a valid domain: '$v'")
            '.' !in v -> bad("DOMAIN_INVALID", "exact-domain rule needs a dot: '$v'")
            else -> null
        }
        RuleMatchType.DOMAIN_SUFFIX ->
            if (isValidDomain(v)) null else bad("DOMAIN_INVALID", "not a valid domain suffix: '$v'")
        RuleMatchType.DOMAIN_KEYWORD -> when {
            v.any { it.isWhitespace() } ->
                bad("KEYWORD_INVALID", "keyword must not contain whitespace")
            else -> null
        }
        RuleMatchType.IP_CIDR ->
            if (parseCidr(v) != null) null else bad("CIDR_INVALID", "not a valid CIDR: '$v'")
        RuleMatchType.GEOIP -> when {
            v == "PRIVATE" || (v.length == 2 && v.all { it in 'A'..'Z' }) -> null
            else -> bad("GEOIP_INVALID", "GeoIP value must be a 2-letter country code or PRIVATE: '$v'")
        }
        RuleMatchType.GEOSITE ->
            if (GEOSITE_SHAPE.matches(v)) null
            else bad("GEOSITE_INVALID", "not a valid GeoSite category: '$v'")
        RuleMatchType.PROCESS_NAME -> when {
            v.contains('/') || v.contains('\\') ->
                bad("PROCESS_INVALID", "process rule takes a basename, not a path: '$v'")
            v != v.trim() -> bad("PROCESS_INVALID", "process name has surrounding whitespace")
            else -> null
        }
    }
}

private fun isValidDomain(v: String): Boolean {
    if (v.isEmpty() || v.length > 253 || v.startsWith('.') || v.endsWith('.')) return false
    if (parseIpv4(v) != null) return false // an IP literal is an IP-CIDR rule, not a domain
    return v.split('.').all { DOMAIN_LABEL.matches(it) }
}

/** Parsed CIDR in canonical network form. */
internal class Cidr(val bytes: ByteArray, val prefixBits: Int) {
    val isV6: Boolean get() = bytes.size == 16

    fun contains(addr: ByteArray): Boolean {
        if (addr.size != bytes.size) return false
        val fullBytes = prefixBits / 8
        for (i in 0 until fullBytes) if (addr[i] != bytes[i]) return false
        val rest = prefixBits % 8
        if (rest == 0) return true
        val mask = (0xFF shl (8 - rest)) and 0xFF
        return (addr[fullBytes].toInt() and mask) == (bytes[fullBytes].toInt() and mask)
    }

    override fun toString(): String =
        (if (isV6) formatIpv6(bytes) else formatIpv4(bytes)) + "/" + prefixBits
}

/** Parses `addr/prefix` (host bits allowed, reduced to network). */
internal fun parseCidr(raw: String): Cidr? {
    val slash = raw.lastIndexOf('/')
    if (slash <= 0) return null
    val addrPart = raw.substring(0, slash)
    val prefixPart = raw.substring(slash + 1)
    if (prefixPart.isEmpty() || !prefixPart.all { it.isDigit() }) return null
    val prefix = prefixPart.toIntOrNull() ?: return null
    val bytes = parseIp(addrPart) ?: return null
    if (prefix < 0 || prefix > bytes.size * 8) return null
    val network = bytes.copyOf()
    for (i in network.indices) {
        val bitsHere = prefix - i * 8
        network[i] = when {
            bitsHere >= 8 -> network[i]
            bitsHere <= 0 -> 0
            else -> (network[i].toInt() and ((0xFF shl (8 - bitsHere)) and 0xFF)).toByte()
        }
    }
    return Cidr(network, prefix)
}

/** Parses an IPv4 or IPv6 literal to raw bytes; null when invalid. */
internal fun parseIp(raw: String): ByteArray? =
    if (':' in raw) parseIpv6(raw) else parseIpv4(raw)

internal fun parseIpv4(raw: String): ByteArray? {
    val parts = raw.split('.')
    if (parts.size != 4) return null
    val out = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        if (part.length > 1 && part[0] == '0') return null // no octal-looking forms
        val n = part.toInt()
        if (n > 255) return null
        out[i] = n.toByte()
    }
    return out
}

internal fun parseIpv6(raw: String): ByteArray? {
    var s = raw
    // Embedded IPv4 tail, e.g. ::ffff:192.0.2.1
    var v4Tail: ByteArray? = null
    if ('.' in s) {
        val colon = s.lastIndexOf(':')
        if (colon < 0) return null
        v4Tail = parseIpv4(s.substring(colon + 1)) ?: return null
        s = s.substring(0, colon + 1) + "0:0"
    }
    val doubleColon = s.indexOf("::")
    val head: List<String>
    val tail: List<String>
    if (doubleColon >= 0) {
        if (s.indexOf("::", doubleColon + 2) >= 0) return null
        val h = s.substring(0, doubleColon)
        val t = s.substring(doubleColon + 2)
        head = if (h.isEmpty()) emptyList() else h.split(':')
        tail = if (t.isEmpty()) emptyList() else t.split(':')
        if (head.size + tail.size > 7) return null
    } else {
        head = s.split(':')
        tail = emptyList()
        if (head.size != 8) return null
    }
    val groups = IntArray(8)
    fun fill(parts: List<String>, offset: Int): Boolean {
        for ((i, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 4) return false
            val n = part.toIntOrNull(16) ?: return false
            if (n > 0xFFFF) return false
            groups[offset + i] = n
        }
        return true
    }
    if (!fill(head, 0)) return null
    if (!fill(tail, 8 - tail.size)) return null
    val out = ByteArray(16)
    for (i in 0 until 8) {
        out[i * 2] = (groups[i] shr 8).toByte()
        out[i * 2 + 1] = groups[i].toByte()
    }
    if (v4Tail != null) v4Tail.copyInto(out, 12)
    return out
}

private fun formatIpv4(bytes: ByteArray): String =
    bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }

private fun formatIpv6(bytes: ByteArray): String {
    val groups = IntArray(8) {
        ((bytes[it * 2].toInt() and 0xFF) shl 8) or (bytes[it * 2 + 1].toInt() and 0xFF)
    }
    // Longest run of zero groups (>= 2) compresses to "::".
    var bestStart = -1
    var bestLen = 0
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLen) {
                bestStart = i
                bestLen = j - i
            }
            i = j
        } else {
            i++
        }
    }
    if (bestLen < 2) bestStart = -1
    val sb = StringBuilder()
    var idx = 0
    while (idx < 8) {
        if (idx == bestStart) {
            if (sb.isEmpty() || !sb.endsWith(':')) sb.append(':')
            sb.append(':')
            idx += bestLen
            continue
        }
        if (sb.isNotEmpty() && !sb.endsWith(':')) sb.append(':')
        sb.append(groups[idx].toString(16))
        idx++
    }
    if (sb.isEmpty()) return "::"
    if (sb.endsWith(':') && !sb.endsWith("::")) sb.append(':')
    return sb.toString()
}

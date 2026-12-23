package com.flylink.shared.core.routing

/**
 * Projection of split-routing settings onto Mihomo configuration:
 * the `rules:` lines (plus the two top-level keys they depend on)
 * that the backend embeds in the per-connection engineConfig.
 *
 * Contract points the backend projection must honour:
 * - The node must be reachable under [ProjectionOptions.proxyTarget]
 *   (default group name `PROXY`): either define a proxy-group with
 *   that name or pass the real group name here. `DIRECT` is Mihomo's
 *   built-in direct outbound.
 * - The fragment always sets `mode: rule`, even for GLOBAL mode
 *   (expressed as a single `MATCH,<target>`). Mihomo's native
 *   `mode: global` routes through the GLOBAL selector, whose
 *   default selection can be DIRECT — a silent leak. Rule mode with
 *   an explicit MATCH cannot drift.
 * - GeoIP/GeoSite rules need geo data files in Mihomo's home. None
 *   are staged in the MSI today, so projection refuses geo rules
 *   unless [ProjectionOptions.geoDataAvailable] is set by whoever
 *   staged the data; Mihomo must never download them at connect
 *   time through the tunnel being built.
 * - PROCESS-NAME rules need `find-process-mode: always`; the
 *   fragment emits it when such a rule is present.
 */
data class ProjectionOptions(
    val proxyTarget: String = "PROXY",
    val geoDataAvailable: Boolean = false,
)

data class MihomoProjection(
    val mode: SplitMode,
    /** Ordered Mihomo rule lines, MATCH last. */
    val rules: List<String>,
    /** `mode:` (+ `find-process-mode:`) + `rules:` YAML fragment. */
    val yamlFragment: String,
    val requiresProcessLookup: Boolean,
    val geoDataRequired: Boolean,
)

private val PROXY_TARGET_SHAPE = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")

/**
 * The effective ordered rule list for a mode, before rendering:
 * built-ins and user rules merged per the mode semantics in
 * [SplitRouting.kt]. The final element is always the fallback,
 * represented as a synthetic rule with id [FALLBACK_RULE_ID].
 * Shared by projection and evaluation so the two can never disagree
 * about what a mode means.
 */
internal fun composedRules(settings: SplitSettings, geoDataAvailable: Boolean): List<SplitRule> {
    val normalized = normalizeSplitSettings(settings)
    val user = normalized.rules.filter { it.enabled }
    val fallback = SplitRule(
        id = FALLBACK_RULE_ID,
        label = "其余流量（兜底）",
        type = RuleMatchType.DOMAIN_SUFFIX, // placeholder; rendered as MATCH
        value = "",
        action = when (normalized.mode) {
            // Global means global: the fallback toggle does not apply.
            SplitMode.GLOBAL -> RuleAction.PROXY
            else -> normalized.fallbackAction
        },
        builtin = true,
    )
    val composed = when (normalized.mode) {
        SplitMode.GLOBAL -> emptyList()
        SplitMode.RULE -> user
        SplitMode.AUTO -> buildList {
            // LAN safety first: a user override cannot proxy the LAN
            // in auto mode (rule mode remains the exact-control path).
            addAll(lanDirectRules())
            val userKeys = user.map { matchKey(it) }.toSet()
            // User overrides next, so e.g. forcing a domestic site
            // through the node works; exact built-in duplicates of a
            // user rule are dropped in favour of the user's action.
            addAll(user)
            addAll(domesticDirectRules().filter { matchKey(it) !in userKeys })
            if (geoDataAvailable) {
                add(
                    SplitRule(
                        id = "builtin-geosite-cn", label = "国内站点（GeoSite）",
                        type = RuleMatchType.GEOSITE, value = "cn",
                        action = RuleAction.DIRECT, builtin = true,
                    ),
                )
                add(
                    SplitRule(
                        id = "builtin-geoip-cn", label = "国内 IP 段（GeoIP）",
                        type = RuleMatchType.GEOIP, value = "CN",
                        action = RuleAction.DIRECT, builtin = true,
                    ),
                )
            }
        }
    }
    // A user rule identical to an earlier composed rule can never
    // fire; drop later exact duplicates (validation already flags
    // duplicates inside the user list itself).
    val seen = mutableSetOf<String>()
    val deduped = composed.filter { seen.add(matchKey(it)) }
    // Engine rule slimming (v0.1.13): a DOMAIN / DOMAIN-SUFFIX
    // rule already covered by an earlier DOMAIN-SUFFIX rule with
    // the same action can never change the outcome either (the
    // earlier rule matches first, same target), so it never
    // reaches Mihomo. A covered rule with a different action is
    // an override and stays, in order.
    val kept = mutableListOf<SplitRule>()
    for (rule in deduped) {
        val covered = (rule.type == RuleMatchType.DOMAIN ||
            rule.type == RuleMatchType.DOMAIN_SUFFIX) &&
            kept.any { earlier ->
                earlier.type == RuleMatchType.DOMAIN_SUFFIX &&
                    earlier.action == rule.action &&
                    (rule.value.equals(earlier.value, ignoreCase = true) ||
                        rule.value.endsWith(
                            "." + earlier.value, ignoreCase = true,
                        ))
            }
        if (!covered) kept += rule
    }
    return kept + fallback
}

internal const val FALLBACK_RULE_ID = "fallback"

private fun matchKey(rule: SplitRule): String =
    "${rule.type.wireName}|${rule.value.lowercase()}"

/** Renders one composed rule as a Mihomo rule line. */
internal fun mihomoRuleLine(rule: SplitRule, proxyTarget: String): String {
    val target = if (rule.action == RuleAction.DIRECT) "DIRECT" else proxyTarget
    if (rule.id == FALLBACK_RULE_ID) return "MATCH,$target"
    val type = when (rule.type) {
        RuleMatchType.IP_CIDR ->
            if (parseCidr(rule.value)?.isV6 == true) "IP-CIDR6" else "IP-CIDR"
        else -> rule.type.mihomoName
    }
    // no-resolve: IP rules must not trigger a DNS lookup of the host
    // name just to decide; domain rules ahead of them already had
    // their chance, and resolving here would leak the query and
    // stall the flow.
    val suffix = when (rule.type) {
        RuleMatchType.IP_CIDR, RuleMatchType.GEOIP -> ",no-resolve"
        else -> ""
    }
    return "$type,${rule.value},$target$suffix"
}

/**
 * Projects [settings] to Mihomo lines + YAML fragment.
 * Throws [SplitRoutingException] on enabled-rule validation issues,
 * an unusable proxy target, or geo rules without staged geo data —
 * all before any config reaches the helper, so a bad rule list
 * fails at save/apply time, never mid-connect.
 */
fun projectToMihomo(
    settings: SplitSettings,
    options: ProjectionOptions = ProjectionOptions(),
): MihomoProjection {
    if (!PROXY_TARGET_SHAPE.matches(options.proxyTarget) ||
        options.proxyTarget in setOf("DIRECT", "REJECT", "GLOBAL")
    ) {
        throw SplitRoutingException(
            "PROXY_TARGET_INVALID",
            "proxy target must be a Mihomo group name, not '${options.proxyTarget}'",
        )
    }
    val enabledIds = settings.rules.filter { it.enabled }.map { it.id }.toSet()
    val issues = validateSplitSettings(settings)
        .filter { it.ruleId == null || it.ruleId in enabledIds }
    if (issues.isNotEmpty()) throw SplitRoutingException(issues)

    val composed = composedRules(settings, options.geoDataAvailable)
    val geoRules = composed.filter {
        it.type == RuleMatchType.GEOIP || it.type == RuleMatchType.GEOSITE
    }
    if (geoRules.isNotEmpty() && !options.geoDataAvailable) {
        throw SplitRoutingException(
            geoRules.map {
                RuleIssue(
                    it.id, "GEO_DATA_UNAVAILABLE",
                    "rule '${it.label}' needs GeoIP/GeoSite data, which is not staged yet",
                )
            },
        )
    }
    val lines = composed.map { mihomoRuleLine(it, options.proxyTarget) }
    val requiresProcessLookup = composed.any { it.type == RuleMatchType.PROCESS_NAME }
    val yaml = buildString {
        append("mode: rule\n")
        if (requiresProcessLookup) append("find-process-mode: always\n")
        append("rules:\n")
        for (line in lines) {
            // Values are validated quote-free; quoting anyway keeps
            // process names with spaces unambiguous YAML scalars.
            append("  - \"").append(line).append("\"\n")
        }
    }
    return MihomoProjection(
        mode = settings.mode,
        rules = lines,
        yamlFragment = yaml,
        requiresProcessLookup = requiresProcessLookup,
        geoDataRequired = geoRules.isNotEmpty(),
    )
}

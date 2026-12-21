package com.flylink.shared.core.routing

/**
 * First-match evaluation of split-routing settings against one flow,
 * mirroring Mihomo's rule semantics. This is what powers a future
 * 当前走向 preview and what the tests use to prove 国内直连、国外代理
 * without a live tunnel; it shares [composedRules] with projection
 * so preview and projected config cannot diverge.
 *
 * GeoIP/GeoSite rules need a data source the engine does not carry:
 * pass [geoLookup] to answer them (e.g. from staged data); without
 * one they simply do not match, which is also why projection
 * refuses to emit them until data exists.
 */

/** One flow to classify. Any field may be absent. */
data class TrafficProbe(
    val host: String? = null,
    val ip: String? = null,
    val processName: String? = null,
)

/** The verdict for one flow, with the rule that decided it. */
data class RoutingDecision(
    val action: RuleAction,
    val matchedRuleId: String,
    val matchedLabel: String,
    /** The Mihomo line that would fire, for display/debugging. */
    val ruleLine: String,
    val mode: SplitMode,
)

/**
 * Answers GEOIP/GEOSITE rules: given the rule and the probe, true =
 * match, false = no match, null = unknown (treated as no match).
 */
typealias GeoLookup = (rule: SplitRule, probe: TrafficProbe) -> Boolean?

fun decideRoute(
    settings: SplitSettings,
    probe: TrafficProbe,
    options: ProjectionOptions = ProjectionOptions(),
    geoLookup: GeoLookup = { _, _ -> null },
): RoutingDecision {
    // Same fail-closed validation as projection, minus the geo-data
    // gate: evaluation with a lookup is meaningful before data ships.
    val enabledIds = settings.rules.filter { it.enabled }.map { it.id }.toSet()
    val issues = validateSplitSettings(settings)
        .filter { it.ruleId == null || it.ruleId in enabledIds }
    if (issues.isNotEmpty()) throw SplitRoutingException(issues)

    val host = probe.host?.trim()?.lowercase()?.removeSuffix(".")?.takeIf { it.isNotEmpty() }
    // A host that is an IP literal also answers IP rules.
    val ipBytes = (probe.ip?.trim()?.let { parseIp(it) })
        ?: host?.let { parseIp(it) }
    val process = probe.processName?.trim()?.takeIf { it.isNotEmpty() }

    for (rule in composedRules(settings, options.geoDataAvailable)) {
        if (matches(rule, host, ipBytes, process, probe, geoLookup)) {
            return RoutingDecision(
                action = rule.action,
                matchedRuleId = rule.id,
                matchedLabel = rule.label,
                ruleLine = mihomoRuleLine(rule, options.proxyTarget),
                mode = settings.mode,
            )
        }
    }
    // composedRules always ends in the MATCH fallback.
    error("unreachable: fallback rule did not match")
}

private fun matches(
    rule: SplitRule,
    host: String?,
    ipBytes: ByteArray?,
    process: String?,
    probe: TrafficProbe,
    geoLookup: GeoLookup,
): Boolean {
    if (rule.id == FALLBACK_RULE_ID) return true
    return when (rule.type) {
        RuleMatchType.DOMAIN -> host != null && host == rule.value
        RuleMatchType.DOMAIN_SUFFIX ->
            host != null && (host == rule.value || host.endsWith("." + rule.value))
        RuleMatchType.DOMAIN_KEYWORD -> host != null && rule.value in host
        RuleMatchType.IP_CIDR -> {
            val cidr = parseCidr(rule.value)
            cidr != null && ipBytes != null && cidr.contains(ipBytes)
        }
        RuleMatchType.GEOIP, RuleMatchType.GEOSITE ->
            geoLookup(rule, probe) == true
        RuleMatchType.PROCESS_NAME ->
            process != null && process.equals(rule.value, ignoreCase = true)
    }
}

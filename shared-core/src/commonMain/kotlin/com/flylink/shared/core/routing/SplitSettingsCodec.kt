package com.flylink.shared.core.routing

import com.flylink.shared.core.ipc.Json

/**
 * Versioned JSON form of [SplitSettings], for persistence and for
 * the future backend request that carries the user's mode/rules.
 * Decoding is strict — unknown mode/type/action, wrong version or
 * oversized input throws [SplitRoutingException] instead of
 * guessing — and the decoded settings still go through
 * [validateSplitSettings] before use.
 *
 * Privacy note for the wiring step: a custom rule list reveals
 * which services a user cares about. Whether rules travel to the
 * backend (which builds the Mihomo config today) or are merged
 * client-side under a revised config-hash contract is a product
 * decision recorded in docs/SPLIT-ROUTING.md, not made here.
 */
object SplitSettingsCodec {
    const val VERSION = 1

    fun encode(settings: SplitSettings): String {
        val normalized = normalizeSplitSettings(settings)
        return Json.encode(
            mapOf(
                "version" to VERSION,
                "mode" to normalized.mode.wireName,
                "fallback" to normalized.fallbackAction.wireName,
                "rules" to normalized.rules.map { rule ->
                    mapOf(
                        "id" to rule.id,
                        "label" to rule.label,
                        "type" to rule.type.wireName,
                        "value" to rule.value,
                        "action" to rule.action.wireName,
                        "enabled" to rule.enabled,
                        "builtin" to rule.builtin,
                    )
                },
            ),
        )
    }

    fun decode(text: String): SplitSettings {
        if (text.encodeToByteArray().size > SplitRoutingLimits.MAX_SETTINGS_JSON_BYTES) {
            throw SplitRoutingException("SETTINGS_TOO_LARGE", "split settings JSON too large")
        }
        val root = try {
            Json.parse(text)
        } catch (e: Exception) {
            throw SplitRoutingException("SETTINGS_JSON_INVALID", "not valid JSON: ${e.message}")
        }
        val obj = root as? Map<*, *>
            ?: throw SplitRoutingException("SETTINGS_JSON_INVALID", "root must be an object")
        val version = (obj["version"] as? Number)?.toInt()
        if (version != VERSION) {
            throw SplitRoutingException("SETTINGS_VERSION_UNSUPPORTED", "version $version")
        }
        val mode = SplitMode.fromWire(obj["mode"] as? String)
            ?: throw SplitRoutingException("SETTINGS_MODE_INVALID", "mode '${obj["mode"]}'")
        val fallback = RuleAction.fromWire(obj["fallback"] as? String)
            ?: throw SplitRoutingException("SETTINGS_FALLBACK_INVALID", "fallback '${obj["fallback"]}'")
        val rawRules = obj["rules"] as? List<*>
            ?: throw SplitRoutingException("SETTINGS_RULES_INVALID", "rules must be an array")
        if (rawRules.size > SplitRoutingLimits.MAX_RULES) {
            throw SplitRoutingException(
                "TOO_MANY_RULES",
                "at most ${SplitRoutingLimits.MAX_RULES} rules, got ${rawRules.size}",
            )
        }
        val rules = rawRules.mapIndexed { index, raw ->
            val r = raw as? Map<*, *>
                ?: throw SplitRoutingException("SETTINGS_RULES_INVALID", "rule $index must be an object")
            fun str(key: String): String = r[key] as? String
                ?: throw SplitRoutingException("SETTINGS_RULES_INVALID", "rule $index: '$key' must be a string")
            val type = RuleMatchType.fromWire(str("type"))
                ?: throw SplitRoutingException("SETTINGS_RULES_INVALID", "rule $index: unknown type '${r["type"]}'")
            val action = RuleAction.fromWire(str("action"))
                ?: throw SplitRoutingException("SETTINGS_RULES_INVALID", "rule $index: unknown action '${r["action"]}'")
            SplitRule(
                id = str("id"),
                label = str("label"),
                type = type,
                value = str("value"),
                action = action,
                enabled = r["enabled"] as? Boolean ?: true,
                builtin = r["builtin"] as? Boolean ?: false,
            )
        }
        val settings = normalizeSplitSettings(
            SplitSettings(mode = mode, rules = rules, fallbackAction = fallback),
        )
        val issues = validateSplitSettings(settings)
        if (issues.isNotEmpty()) throw SplitRoutingException(issues)
        return settings
    }
}

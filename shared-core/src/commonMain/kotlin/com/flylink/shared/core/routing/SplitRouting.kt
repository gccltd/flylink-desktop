package com.flylink.shared.core.routing

/**
 * Split-routing (分流) rule engine model: the backend half of the
 * 分流设置 concept (global / rule / auto). This package is pure,
 * platform-independent logic — mode semantics, the built-in
 * domestic-direct rule set, validation, first-match evaluation and
 * projection onto Mihomo `rules:` lines. It deliberately has no UI,
 * no persistence and no network: wiring it into the connect chain
 * needs a backend Grant-contract decision first (see
 * docs/SPLIT-ROUTING.md), and the concept UI is still awaiting Yi's
 * confirmation, so nothing here changes what the app shows or sends.
 *
 * Mode semantics (concept 2026-12-21):
 * - [SplitMode.GLOBAL] 全局模式: every flow goes through the node.
 * - [SplitMode.RULE] 规则模式: the user's rule list decides, in
 *   order; unmatched traffic takes [SplitSettings.fallbackAction].
 *   The list is respected exactly, including a disabled LAN rule.
 * - [SplitMode.AUTO] 自动分流 (recommended): LAN/private always
 *   direct, the user's enabled rules act as overrides next, then the
 *   built-in domestic-direct set (`.cn` + major domestic services,
 *   plus GeoIP/GeoSite CN when geo data is staged), then the
 *   fallback (proxy by default) — 国内直连、国外代理.
 */
enum class SplitMode(val wireName: String) {
    GLOBAL("global"),
    RULE("rule"),
    AUTO("auto"),
    ;

    companion object {
        /**
         * Parses a wire mode. The legacy connect-intent mode
         * `"default"` (the only value shipped before split routing)
         * reads as [AUTO]; unknown values return null so callers
         * fail closed instead of silently picking a mode.
         */
        fun fromWire(raw: String?): SplitMode? =
            when (raw?.trim()?.lowercase()) {
                "global" -> GLOBAL
                "rule" -> RULE
                "auto", "default" -> AUTO
                else -> null
            }
    }
}

/** Where a matched flow goes: straight out, or through the node. */
enum class RuleAction(val wireName: String) {
    DIRECT("direct"),
    PROXY("proxy"),
    ;

    companion object {
        fun fromWire(raw: String?): RuleAction? =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase() }
    }
}

/**
 * Match kinds the engine can project onto Mihomo. [mihomoName] is the
 * rule-type token Mihomo expects; IP-CIDR covers both families here
 * and projects to IP-CIDR / IP-CIDR6 by address family.
 */
enum class RuleMatchType(val wireName: String, val mihomoName: String) {
    DOMAIN("domain", "DOMAIN"),
    DOMAIN_SUFFIX("domain-suffix", "DOMAIN-SUFFIX"),
    DOMAIN_KEYWORD("domain-keyword", "DOMAIN-KEYWORD"),
    IP_CIDR("ip-cidr", "IP-CIDR"),
    GEOIP("geoip", "GEOIP"),
    GEOSITE("geosite", "GEOSITE"),
    PROCESS_NAME("process-name", "PROCESS-NAME"),
    ;

    companion object {
        fun fromWire(raw: String?): RuleMatchType? =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase() }
    }
}

/**
 * One routing rule. [id] is a stable slug (used by the future UI and
 * by decision reporting); [label] is the human line shown in the
 * rule list; [value] is the match operand in the shape
 * [RuleMatchType] implies (domain, suffix, keyword, CIDR, country,
 * site category, process basename). [builtin] marks engine-supplied
 * rules; user rules keep it false. Values are stored as entered and
 * normalized by [normalizeSplitSettings] before evaluation or
 * projection, so `"*.CN"` and `"cn"` are the same rule.
 */
data class SplitRule(
    val id: String,
    val label: String,
    val type: RuleMatchType,
    val value: String,
    val action: RuleAction,
    val enabled: Boolean = true,
    val builtin: Boolean = false,
)

/**
 * The user's split-routing choice. [rules] is the editable list from
 * the concept screen: it is the whole policy in RULE mode and the
 * override layer in AUTO mode; GLOBAL ignores it. [fallbackAction]
 * is the concept's 其余流量（兜底） row.
 */
data class SplitSettings(
    val mode: SplitMode = SplitMode.AUTO,
    val rules: List<SplitRule> = defaultRuleModeRules(),
    val fallbackAction: RuleAction = RuleAction.PROXY,
) {
    companion object {
        /** Factory defaults: auto split, concept rule list, proxy fallback. */
        fun default(): SplitSettings = SplitSettings()
    }
}

/**
 * LAN / private / link-local ranges that must never enter the
 * tunnel: reaching a printer, NAS or router through a foreign node
 * cannot work, and the TUN gateway itself lives in 172.16.0.0/12.
 * Always applied in AUTO mode; present (toggleable) in the default
 * RULE list. CGNAT 100.64.0.0/10 is included so tailnet peers stay
 * reachable while connected.
 */
fun lanDirectRules(): List<SplitRule> = listOf(
    "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
    "169.254.0.0/16", "100.64.0.0/10", "224.0.0.0/4",
    "::1/128", "fc00::/7", "fe80::/10", "ff00::/8",
).map { cidr ->
    SplitRule(
        id = "builtin-lan-" + cidr.replace(Regex("[^a-z0-9]+"), "-").trim('-'),
        label = "局域网 $cidr",
        type = RuleMatchType.IP_CIDR,
        value = cidr,
        action = RuleAction.DIRECT,
        builtin = true,
    )
}

/**
 * Built-in domestic-direct set for AUTO mode. It is deliberately
 * data-file-free: no GeoIP/GeoSite database is staged in the MSI
 * today, and Mihomo downloading one at connect time (through the
 * tunnel it is about to build, into a per-session home that is
 * deleted on stop) would be a chicken-and-egg failure. The `.cn`
 * suffix plus the major domestic services' suffixes cover the
 * concept's 微信·支付宝·淘宝 row and the common domestic apps;
 * everything else falls through to the proxy fallback. When geo
 * data is staged, projection adds GEOSITE/GEOIP CN on top of this
 * set (see [MihomoProjection]).
 */
fun domesticDirectRules(): List<SplitRule> {
    val suffixes = listOf(
        "cn" to "国内域名（*.cn）",
        "qq.com" to "微信 / QQ",
        "tencent.com" to "腾讯",
        "alipay.com" to "支付宝",
        "aliyun.com" to "阿里云",
        "taobao.com" to "淘宝",
        "tmall.com" to "天猫",
        "jd.com" to "京东",
        "baidu.com" to "百度",
        "bilibili.com" to "哔哩哔哩",
        "douyin.com" to "抖音",
        "kuaishou.com" to "快手",
        "weibo.com" to "微博",
        "zhihu.com" to "知乎",
        "netease.com" to "网易",
        "163.com" to "网易邮箱",
        "sina.com" to "新浪",
        "xiaomi.com" to "小米",
        "huawei.com" to "华为",
        "pinduoduo.com" to "拼多多",
        "meituan.com" to "美团",
        "ctrip.com" to "携程",
        "iqiyi.com" to "爱奇艺",
        "youku.com" to "优酷",
        "ipip.net" to "IPIP 查 IP",
        "3322.net" to "3322 查 IP / DDNS",
        "cip.cc" to "cip.cc 查 IP",
        "oray.com" to "花生壳 / Oray",
    )
    return suffixes.map { (suffix, label) ->
        SplitRule(
            id = "builtin-cn-" + suffix.replace('.', '-'),
            label = label,
            type = RuleMatchType.DOMAIN_SUFFIX,
            value = suffix,
            action = RuleAction.DIRECT,
            builtin = true,
        )
    }
}

/**
 * The concept screen's rule list, expanded to atomic rules: domestic
 * direct, the named foreign services via the node, LAN direct, and
 * (as [SplitSettings.fallbackAction]) everything else via the node.
 * The 国内 IP 段 row is a GeoIP rule shipped disabled: it only
 * becomes usable once geo data is staged, and enabling it early
 * fails projection loudly instead of breaking the connect.
 */
fun defaultRuleModeRules(): List<SplitRule> = buildList {
    addAll(domesticDirectRules())
    add(
        SplitRule(
            id = "geoip-cn",
            label = "国内 IP 段（需 GeoIP 数据）",
            type = RuleMatchType.GEOIP,
            value = "CN",
            action = RuleAction.DIRECT,
            enabled = false,
        ),
    )
    for ((suffix, label) in listOf(
        "google.com" to "Google",
        "youtube.com" to "YouTube",
        "chatgpt.com" to "ChatGPT",
        "openai.com" to "OpenAI",
    )) {
        add(
            SplitRule(
                id = "proxy-" + suffix.replace('.', '-'),
                label = label,
                type = RuleMatchType.DOMAIN_SUFFIX,
                value = suffix,
                action = RuleAction.PROXY,
            ),
        )
    }
    addAll(lanDirectRules())
}

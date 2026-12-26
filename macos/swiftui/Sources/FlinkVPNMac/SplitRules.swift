import Foundation

/// Split-routing rules, ported 1:1 from Windows SplitRules.cs
/// (shared-core default list + drawer groups + Mihomo projection).
/// The node-page drawer edits these; they persist in UserDefaults
/// and the local Mihomo config embeds the composed lines.
struct SplitRule: Codable, Identifiable, Equatable {
    var id: String
    var label: String
    var type: String   // domain-suffix | ip-cidr | geoip | ...
    var value: String
    var action: String // direct | proxy
    var enabled: Bool = true
    var builtin: Bool = false
}

enum SplitRules {
    static let domestic: [(String, String)] = [
        ("cn", "国内域名（*.cn）"), ("qq.com", "微信 / QQ"),
        ("tencent.com", "腾讯"), ("alipay.com", "支付宝"),
        ("aliyun.com", "阿里云"), ("taobao.com", "淘宝"),
        ("tmall.com", "天猫"), ("jd.com", "京东"),
        ("baidu.com", "百度"), ("bilibili.com", "哔哩哔哩"),
        ("douyin.com", "抖音"), ("kuaishou.com", "快手"),
        ("weibo.com", "微博"), ("zhihu.com", "知乎"),
        ("netease.com", "网易"), ("163.com", "网易邮箱"),
        ("sina.com", "新浪"), ("xiaomi.com", "小米"),
        ("huawei.com", "华为"), ("pinduoduo.com", "拼多多"),
        ("meituan.com", "美团"), ("ctrip.com", "携程"),
        ("iqiyi.com", "爱奇艺"), ("youku.com", "优酷"),
        ("ipip.net", "IPIP 查 IP"), ("3322.net", "3322 查 IP / DDNS"),
        ("cip.cc", "cip.cc 查 IP"), ("oray.com", "花生壳 / Oray"),
    ]
    static let lanCidrs = [
        "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
        "169.254.0.0/16", "100.64.0.0/10", "224.0.0.0/4",
        "::1/128", "fc00::/7", "fe80::/10", "ff00::/8",
    ]

    static func defaultRules() -> [SplitRule] {
        var rules = domestic.map {
            SplitRule(id: "builtin-cn-" + $0.0.replacingOccurrences(of: ".", with: "-"),
                      label: $0.1, type: "domain-suffix", value: $0.0,
                      action: "direct", builtin: true)
        }
        // GeoIP ships disabled: no geo data staged, drawer locks it off.
        rules.append(SplitRule(id: "geoip-cn", label: "国内 IP 段（需 GeoIP 数据）",
                               type: "geoip", value: "CN", action: "direct",
                               enabled: false))
        for (suffix, label) in [("google.com", "Google"), ("youtube.com", "YouTube"),
                                ("chatgpt.com", "ChatGPT"), ("openai.com", "OpenAI")] {
            rules.append(SplitRule(
                id: "proxy-" + suffix.replacingOccurrences(of: ".", with: "-"),
                label: label, type: "domain-suffix", value: suffix, action: "proxy"))
        }
        rules += lanRules()
        return rules
    }

    static func lanRules() -> [SplitRule] {
        lanCidrs.map {
            SplitRule(id: "builtin-lan-" + $0.map { $0.isLetter || $0.isNumber ? $0 : "-" }
                        .reduce("") { $0 + String($1) }.trimmingCharacters(in: CharacterSet(charactersIn: "-")),
                      label: "局域网 \($0)", type: "ip-cidr", value: $0,
                      action: "direct", builtin: true)
        }
    }

    // MARK: Persistence
    private static let key = "splitRules"
    static func load() -> [SplitRule] {
        if let data = UserDefaults.standard.data(forKey: key),
           let rules = try? JSONDecoder().decode([SplitRule].self, from: data),
           !rules.isEmpty { return rules }
        return defaultRules()
    }
    static func save(_ rules: [SplitRule]) {
        if let data = try? JSONEncoder().encode(rules) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }

    // MARK: Drawer groups
    struct RuleGroup: Identifiable {
        var id: String; var ruleIds: [String]; var action: String
        var enabled: Bool; var canTurnOn: Bool
    }
    static func groups(_ rules: [SplitRule]) -> [RuleGroup] {
        func group(_ id: String, _ canTurnOn: Bool,
                   _ match: (String) -> Bool) -> RuleGroup? {
            let hit = rules.filter { match($0.id) }
            guard let first = hit.first else { return nil }
            return RuleGroup(id: id, ruleIds: hit.map(\.id), action: first.action,
                             enabled: hit.allSatisfy(\.enabled), canTurnOn: canTurnOn)
        }
        var groups = [
            group("domestic", true) { $0.hasPrefix("builtin-cn-") },
            group("proxy-services", true) { $0.hasPrefix("proxy-") },
            group("lan", true) { $0.hasPrefix("builtin-lan-") },
            group("geoip-cn", false) { $0 == "geoip-cn" },
        ].compactMap { $0 }
        let grouped = Set(groups.flatMap(\.ruleIds))
        let custom = rules.filter { !grouped.contains($0.id) }
        if let first = custom.first {
            groups.append(RuleGroup(id: "custom", ruleIds: custom.map(\.id),
                                    action: first.action,
                                    enabled: custom.allSatisfy(\.enabled),
                                    canTurnOn: true))
        }
        return groups
    }

    static func setGroupEnabled(_ draft: inout [SplitRule],
                                groupId: String, enabled: Bool) {
        if enabled && groupId == "geoip-cn" { return }
        guard let ids = groups(draft).first(where: { $0.id == groupId })
            .map({ Set($0.ruleIds) }) else { return }
        for i in draft.indices where ids.contains(draft[i].id) {
            draft[i].enabled = enabled
        }
    }

    // MARK: Projection
    /// Ordered Mihomo lines, MATCH last. Throws when an enabled
    /// geo rule has no staged geo data (fail-closed, Windows parity).
    static func composeLines(mode: Int, rules: [SplitRule],
                             fallback: String = "proxy") throws -> [String] {
        let user = rules.filter(\.enabled)
        if mode != 0 && user.contains(where: { $0.type == "geoip" || $0.type == "geosite" }) {
            throw AppState.Err("分流规则有问题，当前未连接：国内 IP 段规则需要 GeoIP 数据，暂不可开启，请在节点页管理规则里关闭后重试。(SPLIT_RULES_INVALID)")
        }
        let composed: [SplitRule]
        switch mode {
        case 0: composed = []
        case 1: composed = user
        default:
            var auto = lanRules() + user
            let keys = Set(user.map(matchKey))
            for (suffix, label) in domestic {
                let rule = SplitRule(
                    id: "builtin-cn-" + suffix.replacingOccurrences(of: ".", with: "-"),
                    label: label, type: "domain-suffix", value: suffix,
                    action: "direct", builtin: true)
                if !keys.contains(matchKey(rule)) { auto.append(rule) }
            }
            composed = auto
        }
        var seen = Set<String>(); var kept: [SplitRule] = []
        for rule in composed {
            if !seen.insert(matchKey(rule)).inserted { continue }
            let covered = (rule.type == "domain" || rule.type == "domain-suffix")
                && kept.contains {
                    $0.type == "domain-suffix" && $0.action == rule.action
                        && (rule.value.lowercased() == $0.value.lowercased()
                            || rule.value.lowercased().hasSuffix("." + $0.value.lowercased()))
                }
            if !covered { kept.append(rule) }
        }
        var lines = kept.map(line)
        lines.append(mode == 0 || fallback != "direct" ? "MATCH,PROXY" : "MATCH,DIRECT")
        return lines
    }

    private static func matchKey(_ r: SplitRule) -> String {
        "\(r.type)|\(r.value.lowercased())"
    }
    private static func line(_ r: SplitRule) -> String {
        let target = r.action == "direct" ? "DIRECT" : "PROXY"
        let type: String
        switch r.type {
        case "domain": type = "DOMAIN"
        case "domain-suffix": type = "DOMAIN-SUFFIX"
        case "domain-keyword": type = "DOMAIN-KEYWORD"
        case "ip-cidr": type = r.value.contains(":") ? "IP-CIDR6" : "IP-CIDR"
        case "geoip": type = "GEOIP"
        case "geosite": type = "GEOSITE"
        case "process-name": type = "PROCESS-NAME"
        default: type = r.type.uppercased()
        }
        let suffix = (r.type == "ip-cidr" || r.type == "geoip") ? ",no-resolve" : ""
        return "\(type),\(r.value),\(target)\(suffix)"
    }
}

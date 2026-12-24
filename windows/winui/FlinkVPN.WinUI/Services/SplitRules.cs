namespace FlinkVPN.WinUI.Services;

/// <summary>One split-routing rule, wire shape shared with
/// shared-core SplitRule (SplitSettingsCodec v1 fields).</summary>
public sealed class SplitRule
{
    public string Id { get; set; } = "";
    public string Label { get; set; } = "";
    /// <summary>domain|domain-suffix|domain-keyword|ip-cidr|geoip|
    /// geosite|process-name</summary>
    public string Type { get; set; } = "domain-suffix";
    public string Value { get; set; } = "";
    /// <summary>direct|proxy</summary>
    public string Action { get; set; } = "direct";
    public bool Enabled { get; set; } = true;
    public bool Builtin { get; set; }

    public SplitRule Clone() => new()
    {
        Id = Id, Label = Label, Type = Type, Value = Value,
        Action = Action, Enabled = Enabled, Builtin = Builtin,
    };
}

/// <summary>
/// Split-routing rules ported from shared-core routing
/// (SplitRouting.kt default list, MihomoProjection composedRules,
/// SplitModeUi.kt rule groups). The drawer edits these, they
/// persist in SettingsStore, subscription-link connections embed
/// them in the local projection (SubLinkLocal), and account-mode
/// connections validate them fail-closed before the Grant chain
/// exactly as Compose EngineController.validateSplitIntent does
/// (the backend still builds the account projection from the mode
/// alone; rules do not travel to the backend — same contract as
/// Compose, see docs/SPLIT-ROUTING.md).
/// </summary>
public static class SplitRules
{
    private static readonly (string Suffix, string Label)[] Domestic =
    {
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
    };

    private static readonly string[] LanCidrs =
    {
        "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
        "169.254.0.0/16", "100.64.0.0/10", "224.0.0.0/4",
        "::1/128", "fc00::/7", "fe80::/10", "ff00::/8",
    };

    /// <summary>shared-core defaultRuleModeRules(), in order.</summary>
    public static List<SplitRule> DefaultRules()
    {
        var rules = new List<SplitRule>();
        foreach (var (suffix, label) in Domestic)
            rules.Add(new SplitRule
            {
                Id = "builtin-cn-" + suffix.Replace('.', '-'),
                Label = label, Type = "domain-suffix", Value = suffix,
                Action = "direct", Builtin = true,
            });
        // GeoIP row ships disabled: no geo data is staged, and
        // enabling it fails projection loudly (drawer locks it off).
        rules.Add(new SplitRule
        {
            Id = "geoip-cn", Label = "国内 IP 段（需 GeoIP 数据）",
            Type = "geoip", Value = "CN", Action = "direct",
            Enabled = false,
        });
        foreach (var (suffix, label) in new[]
        {
            ("google.com", "Google"), ("youtube.com", "YouTube"),
            ("chatgpt.com", "ChatGPT"), ("openai.com", "OpenAI"),
        })
            rules.Add(new SplitRule
            {
                Id = "proxy-" + suffix.Replace('.', '-'),
                Label = label, Type = "domain-suffix", Value = suffix,
                Action = "proxy",
            });
        rules.AddRange(LanRules());
        return rules;
    }

    private static List<SplitRule> LanRules() => LanCidrs.Select(cidr =>
        new SplitRule
        {
            Id = "builtin-lan-" + System.Text.RegularExpressions.Regex
                .Replace(cidr, "[^a-z0-9]+", "-").Trim('-'),
            Label = $"局域网 {cidr}", Type = "ip-cidr", Value = cidr,
            Action = "direct", Builtin = true,
        }).ToList();

    // ---------- drawer groups (SplitModeUi.splitRuleGroups) ----------

    public sealed record RuleGroup(string Id, List<string> RuleIds,
        string Action, bool Enabled, bool CanTurnOn);

    public static List<RuleGroup> Groups(IReadOnlyList<SplitRule> rules)
    {
        RuleGroup? Group(string id, bool canTurnOn,
            Func<string, bool> match)
        {
            var hit = rules.Where(r => match(r.Id)).ToList();
            return hit.Count == 0 ? null : new RuleGroup(id,
                hit.Select(r => r.Id).ToList(), hit[0].Action,
                hit.All(r => r.Enabled), canTurnOn);
        }
        var groups = new[]
        {
            Group("domestic", true, id => id.StartsWith("builtin-cn-")),
            Group("proxy-services", true, id => id.StartsWith("proxy-")),
            Group("lan", true, id => id.StartsWith("builtin-lan-")),
            Group("geoip-cn", false, id => id == "geoip-cn"),
        }.Where(g => g != null).Select(g => g!).ToList();
        var grouped = groups.SelectMany(g => g.RuleIds).ToHashSet();
        var custom = rules.Where(r => !grouped.Contains(r.Id)).ToList();
        if (custom.Count > 0)
            groups.Add(new RuleGroup("custom",
                custom.Select(r => r.Id).ToList(), custom[0].Action,
                custom.All(r => r.Enabled), true));
        return groups;
    }

    /// <summary>Set every rule of a group on/off in a draft copy.
    /// The GeoIP group can only be turned off until geo data is
    /// staged (SplitModeUi.withSplitRuleGroupEnabled parity).</summary>
    public static void SetGroupEnabled(List<SplitRule> draft,
        string groupId, bool enabled)
    {
        if (enabled && groupId == "geoip-cn") return;
        var ids = Groups(draft).FirstOrDefault(g => g.Id == groupId)
            ?.RuleIds.ToHashSet();
        if (ids == null) return;
        foreach (var rule in draft)
            if (ids.Contains(rule.Id)) rule.Enabled = enabled;
    }

    // ---------- projection (MihomoProjection.composedRules) ----------

    /// <summary>
    /// Ordered Mihomo rule lines for a mode, MATCH last. Global is
    /// a single MATCH,PROXY; rule respects the enabled list exactly;
    /// auto puts LAN direct first, then enabled rules as overrides,
    /// then the domestic-direct built-ins not already covered.
    /// Throws a plain InvalidOperationException when an enabled
    /// geo rule has no staged geo data, before any config is built.
    /// </summary>
    public static List<string> ComposeLines(string mode,
        IReadOnlyList<SplitRule> rules, string fallbackAction)
    {
        var user = rules.Where(r => r.Enabled).ToList();
        var geo = user.Where(r => r.Type is "geoip" or "geosite").ToList();
        if (mode != "global" && geo.Count > 0)
            throw new InvalidOperationException(
                "分流规则有问题，当前未连接：国内 IP 段规则需要 GeoIP 数据，" +
                "暂不可开启，请在节点页管理规则里关闭后重试。(SPLIT_RULES_INVALID)");
        List<SplitRule> composed = mode switch
        {
            "global" => new List<SplitRule>(),
            "rule" => user,
            _ => ComposeAuto(user),
        };
        // Later exact duplicates can never fire; a domain rule
        // already covered by an earlier same-action suffix rule
        // cannot change the outcome either (engine slimming).
        var seen = new HashSet<string>();
        var kept = new List<SplitRule>();
        foreach (var rule in composed)
        {
            if (!seen.Add(MatchKey(rule))) continue;
            var covered = rule.Type is "domain" or "domain-suffix" &&
                kept.Any(e => e.Type == "domain-suffix" &&
                    e.Action == rule.Action &&
                    (rule.Value.Equals(e.Value,
                        StringComparison.OrdinalIgnoreCase) ||
                     rule.Value.EndsWith("." + e.Value,
                        StringComparison.OrdinalIgnoreCase)));
            if (!covered) kept.Add(rule);
        }
        var lines = kept.Select(Line).ToList();
        var fallback = mode == "global" ? "proxy" : fallbackAction;
        lines.Add(fallback == "direct" ? "MATCH,DIRECT" : "MATCH,PROXY");
        return lines;
    }

    private static List<SplitRule> ComposeAuto(List<SplitRule> user)
    {
        var composed = new List<SplitRule>();
        composed.AddRange(LanRules());
        composed.AddRange(user);
        var userKeys = user.Select(MatchKey).ToHashSet();
        foreach (var (suffix, label) in Domestic)
        {
            var rule = new SplitRule
            {
                Id = "builtin-cn-" + suffix.Replace('.', '-'),
                Label = label, Type = "domain-suffix", Value = suffix,
                Action = "direct", Builtin = true,
            };
            if (!userKeys.Contains(MatchKey(rule))) composed.Add(rule);
        }
        return composed;
    }

    private static string MatchKey(SplitRule rule) =>
        $"{rule.Type}|{rule.Value.ToLowerInvariant()}";

    private static string Line(SplitRule rule)
    {
        var target = rule.Action == "direct" ? "DIRECT" : "PROXY";
        var type = rule.Type switch
        {
            "domain" => "DOMAIN",
            "domain-suffix" => "DOMAIN-SUFFIX",
            "domain-keyword" => "DOMAIN-KEYWORD",
            "ip-cidr" => rule.Value.Contains(':') ? "IP-CIDR6" : "IP-CIDR",
            "geoip" => "GEOIP",
            "geosite" => "GEOSITE",
            "process-name" => "PROCESS-NAME",
            _ => rule.Type.ToUpperInvariant(),
        };
        var suffix = rule.Type is "ip-cidr" or "geoip" ? ",no-resolve" : "";
        return $"{type},{rule.Value},{target}{suffix}";
    }

    /// <summary>Fail-closed connect-time check (Compose
    /// validateSplitIntent): mode known and rules projectable.</summary>
    public static void ValidateForConnect(string mode,
        IReadOnlyList<SplitRule> rules, string fallbackAction)
    {
        if (mode is not ("auto" or "global" or "rule"))
            throw new InvalidOperationException(
                "连接失败：分流模式不识别，当前未连接，请在节点页重新选择分流模式。(SPLIT_MODE_UNKNOWN)");
        ComposeLines(mode, rules, fallbackAction);
    }
}

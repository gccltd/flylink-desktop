using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// Subscription-link local connect chain, ported from shared-core
/// SubscriptionLink.kt + AccountController.localConnectIntent +
/// EngineController's engine.startLocal branch.
///
/// Security shape (same as Compose): a subscription is third-party
/// input. Display nodes (AccountSync.ParseNodes) never carry
/// credentials; in parallel this class retains the raw proxy config
/// needed to actually connect, in memory only, after a strict field
/// whitelist. Nothing here is persisted or logged, ToString output
/// is redacted, and the generated single-node projection is
/// re-validated helper-side on the engine.startLocal channel
/// (windows/helper/internal/engine/local_config.go). The account
/// (Grant) channel is untouched: subscription nodes have no Grant
/// node id and this store is cleared on every identity switch.
/// </summary>
public static class SubLinkLocal
{
    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    /// <summary>Connect payload for one subscription node. The
    /// projection carries credentials: wipe it after staging.</summary>
    public sealed class LocalIntent
    {
        internal LocalIntent(string? nodeName, byte[] projection)
        {
            NodeName = nodeName;
            Projection = projection;
        }

        public string? NodeName { get; }
        public byte[] Projection { get; }

        public void Wipe() => CryptographicOperations.ZeroMemory(Projection);

        public override string ToString() =>
            $"LocalIntent(nodeName={NodeName}, projection=[REDACTED])";
    }

    private static readonly object Gate = new();
    private static Dictionary<string, RawProxy> _rawByNodeId = new();

    /// <summary>Drop every retained credential (identity switch,
    /// sign-out, account login). Strings cannot be reliably wiped
    /// in place; dropping the only reference is the same contract
    /// as Compose clearing its rawSubProxies map.</summary>
    public static void Clear()
    {
        lock (Gate) _rawByNodeId = new Dictionary<string, RawProxy>();
    }

    public static int RetainedCount
    {
        get { lock (Gate) return _rawByNodeId.Count; }
    }

    private static readonly HashSet<string> SupportedProtocols = new()
    {
        "ss", "vless", "hysteria2", "tuic", "trojan", "vmess",
    };

    /// <summary>Normalised protocol name (hy2/shadowsocks aliases).</summary>
    private static string NormalizeProtocol(string raw) =>
        raw.Trim().ToLowerInvariant() switch
        {
            "hy2" => "hysteria2",
            "shadowsocks" => "ss",
            var p => p,
        };

    // ---------- artifact decoding ----------

    /// <summary>
    /// Whole-package base64 layer of generic subscriptions: when the
    /// artifact is neither Clash YAML nor a URI list but decodes
    /// (std or URL-safe base64, whitespace tolerated) to one of
    /// those, use the decoded text. Anything else is returned
    /// unchanged so the caller reports an honest "no nodes".
    /// </summary>
    public static string DecodeArtifact(string artifact)
    {
        var trimmed = artifact.Trim();
        if (trimmed.Contains("proxies:") || trimmed.Contains("://"))
            return artifact;
        var compact = new string(trimmed.Where(c => !char.IsWhiteSpace(c)).ToArray());
        if (compact.Length < 16) return artifact;
        var bytes = DecodeBase64(compact);
        if (bytes == null || bytes.Length > 4_000_000) return artifact;
        var decoded = Encoding.UTF8.GetString(bytes);
        return decoded.Contains("://") || decoded.Contains("proxies:")
            ? decoded
            : artifact;
    }

    /// <summary>Base64 / base64url decode; null on any invalid
    /// character. Padding optional (subscription style).</summary>
    private static byte[]? DecodeBase64(string text)
    {
        var clean = text.Trim().TrimEnd('=');
        if (clean.Length == 0) return null;
        var output = new List<byte>(clean.Length * 3 / 4 + 3);
        var acc = 0;
        var accBits = 0;
        foreach (var c in clean)
        {
            var v = c switch
            {
                >= 'A' and <= 'Z' => c - 'A',
                >= 'a' and <= 'z' => c - 'a' + 26,
                >= '0' and <= '9' => c - '0' + 52,
                '+' or '-' => 62,
                '/' or '_' => 63,
                _ => -1,
            };
            if (v < 0) return null;
            acc = (acc << 6) | v;
            accBits += 6;
            if (accBits >= 8)
            {
                accBits -= 8;
                output.Add((byte)(acc >> accBits));
            }
        }
        return output.ToArray();
    }

    private static string? DecodeBase64ToString(string text)
    {
        var bytes = DecodeBase64(text);
        return bytes == null ? null : Encoding.UTF8.GetString(bytes);
    }

    // ---------- retention ----------

    /// <summary>
    /// Parse the raw (credential-bearing) side of a decoded
    /// subscription artifact and retain it in memory, keyed by the
    /// display node id. Only entries that line up with a non-info
    /// display node are kept; raw-only entries (flow-style proxies
    /// the display parser cannot see) are returned as extra display
    /// nodes, mirroring Compose's display/raw merge. The previous
    /// store is replaced only when at least one connectable node
    /// was found, so a failed import/sync keeps the old nodes
    /// usable (Compose keepExisting). Returns the connectable
    /// count; 0 means nothing was committed.
    /// </summary>
    public static (int Connectable, List<AppState.NodeItem> ExtraNodes) TryRetain(
        string decodedArtifact, IReadOnlyCollection<AppState.NodeItem> displayNodes)
    {
        var extra = new List<AppState.NodeItem>();
        if (decodedArtifact.Length > 4_000_000) return (0, extra);
        var entries = decodedArtifact.Contains("proxies:")
            ? ParseClashRawProxies(decodedArtifact)
            : ParseUriRawProxies(decodedArtifact);
        var displayIds = new HashSet<string>(
            displayNodes.Where(n => !n.Info).Select(n => n.Id));
        var candidate = new Dictionary<string, RawProxy>();
        foreach (var entry in entries)
        {
            if (entry.Raw == null || IsInfoName(entry.Name)) continue;
            if (candidate.Count >= 512 && !candidate.ContainsKey(entry.Id))
                break;
            // First entry wins, matching the display parser's
            // first-wins de-duplication by fingerprint.
            if (!candidate.TryAdd(entry.Id, entry.Raw)) continue;
            if (!displayIds.Contains(entry.Id) &&
                extra.All(n => n.Id != entry.Id))
            {
                var (region, flag, display) =
                    AccountSync.RegionOf(entry.Name);
                extra.Add(new AppState.NodeItem
                {
                    Id = entry.Id,
                    // Subscription nodes never carry a Grant node id;
                    // the local channel is their only connect path.
                    GrantNodeId = "",
                    Region = region,
                    Flag = flag,
                    Name = display,
                    Protocol = entry.Raw.Protocol.ToUpperInvariant(),
                    Host = entry.Raw.Server,
                    Port = entry.Raw.Port,
                });
            }
        }
        // Raw entries that never became a display node still count
        // as connectable only via the extra node above; entries
        // whose display row is an info notice were skipped already.
        var connectable = candidate.Count;
        if (connectable == 0) return (0, new List<AppState.NodeItem>());
        lock (Gate) _rawByNodeId = candidate;
        return (connectable, extra);
    }

    private static readonly Regex InfoNamePattern = new(
        "(剩余流量|已用流量|总流量|流量|套餐到期|到期时间|过期时间|到期|官网|网址|客服|重置)\\s*[:：]|(?i)\\b(?:remaining\\s+traffic|traffic|expire|expiry|expiration|website)\\s*[:：]");

    private static bool IsInfoName(string name) => InfoNamePattern.IsMatch(name);

    // ---------- local connect intent ----------

    /// <summary>
    /// Build the connect intent for the selected subscription node:
    /// resolve its endpoint to a public IP (the helper bypass-route
    /// target), then generate the single-node projection with the
    /// current split mode and kill-switch setting. Throws
    /// InvalidOperationException with a plain message when the node
    /// cannot connect right now; never fakes a connection.
    /// </summary>
    public static async Task<LocalIntent> BuildIntentAsync(
        string nodeId, string? nodeName, string? mode, bool killSwitch,
        CancellationToken ct = default)
    {
        var splitMode = mode?.Trim().ToLowerInvariant() switch
        {
            "global" => "global",
            "rule" => "rule",
            // Legacy pre-split-routing value reads as auto
            // (shared-core SplitMode.fromWire parity).
            "auto" or "default" => "auto",
            _ => throw new InvalidOperationException(Tr(
                "连接失败：分流模式不识别，当前未连接，请在节点页重新选择分流模式。(SPLIT_MODE_UNKNOWN)",
                "Connection failed: unrecognized split-routing mode, and you are not connected. Choose the split-routing mode again on the Nodes page (SPLIT_MODE_UNKNOWN).")),
        };
        RawProxy? raw = null;
        lock (Gate) _rawByNodeId.TryGetValue(nodeId, out raw);
        if (raw == null)
            throw new InvalidOperationException(Tr(
                "这个节点暂时不能连接，请同步订阅后重试或换一个节点。(LOCAL_NODE_UNAVAILABLE)",
                "This node can't connect right now. Sync your subscription and try again, or choose another node (LOCAL_NODE_UNAVAILABLE)."));
        var endpoint = await ResolvePublicEndpointAsync(raw.Server, ct);
        if (endpoint == null)
            throw new InvalidOperationException(Tr(
                "连不上所选节点（地址解析失败），请换一个节点或稍后重试。(LOCAL_ENDPOINT_UNRESOLVED)",
                "Could not reach the selected node (its address could not be resolved). Choose another node or try again later (LOCAL_ENDPOINT_UNRESOLVED)."));
        var projection = BuildProjection(raw, endpoint, splitMode, killSwitch);
        return new LocalIntent(nodeName, Encoding.UTF8.GetBytes(projection));
    }

    /// <summary>
    /// Resolve a node server to one public IP literal, preferring
    /// IPv4 (Compose resolvePublicEndpoint). Loopback / private /
    /// link-local / multicast / unspecified answers are refused:
    /// the helper re-checks the same rule, and a subscription must
    /// never pin the bypass route into the LAN.
    /// </summary>
    private static async Task<string?> ResolvePublicEndpointAsync(
        string server, CancellationToken ct)
    {
        IPAddress[] addresses;
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(15));
        try
        {
            addresses = await Dns.GetHostAddressesAsync(
                    server.Trim().Trim('[', ']'))
                .WaitAsync(timeout.Token);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            return null;
        }
        var normalized = addresses.Select(a =>
            a.IsIPv4MappedToIPv6 ? a.MapToIPv4() : a).ToList();
        var chosen = normalized.FirstOrDefault(a =>
                a.AddressFamily == AddressFamily.InterNetwork && IsPublic(a))
            ?? normalized.FirstOrDefault(IsPublic);
        return chosen?.ToString();
    }

    private static bool IsPublic(IPAddress address)
    {
        if (IPAddress.IsLoopback(address)) return false;
        var b = address.GetAddressBytes();
        if (address.AddressFamily == AddressFamily.InterNetwork)
        {
            if (b is [0, 0, 0, 0]) return false;               // unspecified
            if (b[0] == 10) return false;                      // 10/8
            if (b[0] == 172 && b[1] is >= 16 and <= 31) return false;
            if (b[0] == 192 && b[1] == 168) return false;      // 192.168/16
            if (b[0] == 169 && b[1] == 254) return false;      // link-local
            if (b[0] is >= 224 and <= 239) return false;       // multicast
            return true;
        }
        if (address.AddressFamily == AddressFamily.InterNetworkV6)
        {
            if (address.Equals(IPAddress.IPv6Any)) return false;
            if (address.Equals(IPAddress.IPv6Loopback)) return false;
            if ((b[0] & 0xfe) == 0xfc) return false;           // fc00::/7
            if (b[0] == 0xfe && (b[1] & 0xc0) == 0x80) return false; // fe80::/10
            if (b[0] == 0xff) return false;                    // ff00::/8
            return true;
        }
        return false;
    }

    /// <summary>True when [host] is an IPv4/IPv6 literal.</summary>
    private static bool IsIpLiteral(string host)
    {
        var h = host.Trim().Trim('[', ']');
        if (h.Contains(':'))
            return h.All(c => c is >= '0' and <= '9' or >= 'a' and <= 'f'
                or >= 'A' and <= 'F' or ':' or '.');
        var parts = h.Split('.');
        return parts.Length == 4 && parts.All(p =>
            p.Length > 0 && p.All(char.IsDigit) &&
            int.TryParse(p, out var n) && n is >= 0 and <= 255);
    }

    // ---------- retained model ----------

    /// <summary>YAML value subset retained for one proxy.</summary>
    private abstract record SubYaml;
    private sealed record Scalar(string Value, bool ForceString = false) : SubYaml;
    private sealed record Seq(List<SubYaml> Items) : SubYaml;
    private sealed record Mapping(Dictionary<string, SubYaml> Fields) : SubYaml;

    /// <summary>
    /// One retained raw proxy. Fields is already whitelist-filtered
    /// and contains credentials: memory only, never logged, never
    /// persisted, never put in UI state.
    /// </summary>
    private sealed class RawProxy
    {
        public required string Protocol { get; init; }
        public required string Server { get; init; }
        public required int Port { get; init; }
        public required Dictionary<string, SubYaml> Fields { get; init; }

        public override string ToString() =>
            $"RawProxy(protocol={Protocol}, server=[REDACTED], port={Port}, " +
            $"fields=[{string.Join(",", Fields.Keys)}])";
    }

    private sealed record RawEntry(string Id, string Name, RawProxy? Raw);

    /// <summary>FNV-1a 64 fingerprint; identity only. Must stay in
    /// lockstep with AccountSync.Fingerprint so raw entries line up
    /// with display node ids.</summary>
    private static string Fingerprint(params string[] parts)
    {
        var hash = 0xcbf29ce484222325UL;
        foreach (var part in parts)
        {
            foreach (var ch in part) { hash ^= ch; hash *= 0x100000001b3UL; }
            hash ^= 0x1f; hash *= 0x100000001b3UL;
        }
        return "node-" + hash.ToString("x16");
    }

    // ---------- whitelist ----------

    /// <summary>Proxy keys that may reach Mihomo (audit whitelist,
    /// identical to shared-core and the helper's localProxyKeys).</summary>
    private static readonly HashSet<string> ProxyFieldWhitelist = new()
    {
        "name", "type", "server", "port", "udp", "ip-version", "tfo",
        "mptcp", "keep-alive-interval", "fast-open",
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
    };

    /// <summary>Keys rejected at any nesting depth, even inside
    /// *-opts maps. ("port" is the proxy's own port and stays
    /// whitelisted; the listener ports are the abuse surface.)</summary>
    private static readonly HashSet<string> DangerousKeys = new()
    {
        "external-controller", "external-controller-tls", "external-ui",
        "external-ui-url", "allow-lan", "bind-address", "script",
        "proxy-providers", "rule-providers", "listeners",
        "socks-port", "mixed-port", "redir-port", "tproxy-port",
        "secret", "authentication", "skip-auth-prefixes",
        "lan-allowed-ips", "lan-disallowed-ips", "dialer-proxy",
        "interface-name", "routing-mark", "smux", "ss-opts",
        "restls-opts", "shadow-tls-opts",
        // Helper-side dangerous list also rejects nested "listen"
        // (local_config.go); dropping it here keeps one nested key
        // from refusing the whole node at connect time.
        "listen",
    };

    private static readonly Regex NestedKeyShape =
        new("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

    private static SubYaml? WhitelistValue(string key, SubYaml value, int depth)
    {
        if (depth > 3) return null;
        switch (value)
        {
            case Scalar scalar:
                // The helper refuses control characters and tabs in
                // the generated config and caps scalars at 4096
                // bytes; dropping the field here keeps one bad value
                // from refusing the whole node at connect time.
                if (scalar.Value.Any(c => c < 0x20 || c == 0x7f)) return null;
                return Encoding.UTF8.GetByteCount(scalar.Value) <= 4096
                    ? scalar
                    : null;
            case Seq seq:
            {
                var items = seq.Items
                    .Select(item => WhitelistValue(key, item, depth + 1))
                    .ToList();
                // A list that loses entries to filtering is dropped
                // whole rather than silently changing meaning
                // (e.g. alpn).
                return items.All(i => i != null) && items.Count <= 32
                    ? new Seq(items.Select(i => i!).ToList())
                    : null;
            }
            case Mapping mapping:
            {
                var output = new Dictionary<string, SubYaml>();
                foreach (var (k, v) in mapping.Fields)
                {
                    if (DangerousKeys.Contains(k) ||
                        !NestedKeyShape.IsMatch(k))
                        continue;
                    var kept = WhitelistValue(k, v, depth + 1);
                    if (kept != null) output[k] = kept;
                }
                return output.Count == 0 ? null : new Mapping(output);
            }
            default:
                return null;
        }
    }

    /// <summary>Filter one raw proxy map to the whitelist; null
    /// when the node is unsupported or missing credential material
    /// (shown as unusable instead of failing mysteriously later).</summary>
    private static RawProxy? BuildRawProxy(Dictionary<string, SubYaml> fields)
    {
        var kept = new Dictionary<string, SubYaml>();
        foreach (var (key, value) in fields)
        {
            if (!ProxyFieldWhitelist.Contains(key) ||
                DangerousKeys.Contains(key))
                continue;
            var filtered = WhitelistValue(key, value, 0);
            if (filtered != null) kept[key] = filtered;
        }
        string? ScalarOf(string key) =>
            kept.TryGetValue(key, out var v) && v is Scalar s &&
            !string.IsNullOrWhiteSpace(s.Value)
                ? s.Value.Trim()
                : null;
        var type = ScalarOf("type");
        if (type == null) return null;
        var protocol = NormalizeProtocol(type);
        if (!SupportedProtocols.Contains(protocol)) return null;
        var server = ScalarOf("server");
        if (server == null) return null;
        if (server.Any(c => char.IsWhiteSpace(c) || c < 0x20)) return null;
        if (!int.TryParse(ScalarOf("port"), out var port) ||
            port is < 1 or > 65535)
            return null;
        var complete = protocol switch
        {
            "ss" => ScalarOf("cipher") != null && ScalarOf("password") != null,
            "vless" or "vmess" => ScalarOf("uuid") != null,
            "trojan" => ScalarOf("password") != null,
            "hysteria2" => ScalarOf("password") != null || ScalarOf("auth") != null,
            "tuic" => ScalarOf("uuid") != null,
            _ => false,
        };
        if (!complete) return null;
        kept["type"] = new Scalar(protocol, ForceString: true);
        return new RawProxy
        {
            Protocol = protocol, Server = server, Port = port, Fields = kept,
        };
    }

    // ---------- Clash YAML raw proxies ----------

    private sealed class YamlLine
    {
        public required int Indent { get; init; }
        public required string Content { get; init; }
    }

    private static List<YamlLine> YamlLines(string text)
    {
        var lines = new List<YamlLine>();
        foreach (var raw in text.Split('\n'))
        {
            var line = raw.TrimEnd('\r');
            if (string.IsNullOrWhiteSpace(line)) continue;
            var trimmed = line.Trim();
            if (trimmed.StartsWith("#")) continue;
            lines.Add(new YamlLine
            {
                Indent = line.Length - line.TrimStart().Length,
                Content = trimmed,
            });
        }
        return lines;
    }

    /// <summary>
    /// Minimal YAML subset parser for the proxies: list: block/flow
    /// maps and lists, quoted/plain scalars. Anchors, tags and
    /// block scalars are refused (that node becomes unusable,
    /// never guessed). Ported from SubscriptionLink.kt.
    /// </summary>
    private sealed class YamlSubsetParser(List<YamlLine> lines)
    {
        private int _index;

        public SubYaml? ParseBlock(int indent)
        {
            if (_index >= lines.Count) return null;
            var first = lines[_index];
            if (first.Indent < indent) return null;
            if (first.Content == "-" || first.Content.StartsWith("- "))
                return ParseSeq(first.Indent);
            if (IsMapEntry(first.Content)) return ParseMap(first.Indent);
            _index++;
            return ParseInline(first.Content);
        }

        private SubYaml ParseSeq(int indent)
        {
            var items = new List<SubYaml>();
            while (_index < lines.Count)
            {
                var line = lines[_index];
                if (line.Indent != indent ||
                    !(line.Content == "-" || line.Content.StartsWith("- ")))
                    break;
                var rest = line.Content[1..].Trim();
                if (rest.Length == 0)
                {
                    _index++;
                    var item = ParseBlock(indent + 1);
                    if (item != null) items.Add(item);
                }
                else if (IsMapEntry(rest))
                {
                    // "- name: X" opens a map whose following keys
                    // sit at a deeper indent; rewrite in place.
                    lines[_index] = new YamlLine
                    {
                        Indent = indent + 2, Content = rest,
                    };
                    var item = ParseMap(indent + 2);
                    if (item != null) items.Add(item);
                }
                else
                {
                    _index++;
                    var item = ParseInline(rest);
                    if (item != null) items.Add(item);
                }
                if (items.Count > 1024) break;
            }
            return new Seq(items);
        }

        private SubYaml ParseMap(int indent)
        {
            var fields = new Dictionary<string, SubYaml>();
            while (_index < lines.Count)
            {
                var line = lines[_index];
                if (line.Indent != indent || !IsMapEntry(line.Content))
                    break;
                var colon = line.Content.IndexOf(':');
                var key = line.Content[..colon].Trim().Trim('"', '\'');
                var rest = line.Content[(colon + 1)..].Trim();
                _index++;
                SubYaml? value;
                if (rest.Length > 0)
                    value = ParseInline(rest);
                else if (_index < lines.Count &&
                         lines[_index].Indent > indent)
                    value = ParseBlock(lines[_index].Indent);
                else if (_index < lines.Count &&
                         lines[_index].Indent == indent &&
                         (lines[_index].Content == "-" ||
                          lines[_index].Content.StartsWith("- ")))
                    value = ParseSeq(indent);
                else
                    value = new Scalar("");
                if (key.Length > 0 && value != null &&
                    !fields.ContainsKey(key))
                    fields[key] = value;
            }
            return new Mapping(fields);
        }

        private static bool IsMapEntry(string content)
        {
            if (content.StartsWith("{") || content.StartsWith("["))
                return false;
            var colon = content.IndexOf(':');
            if (colon <= 0) return false;
            return colon + 1 >= content.Length || content[colon + 1] == ' ';
        }

        /// <summary>Inline flow value / scalar.</summary>
        public static SubYaml? ParseInline(string text)
        {
            var t = text.Trim();
            if (t.Length == 0) return new Scalar("");
            if (t.StartsWith("&") || t.StartsWith("*") ||
                t.StartsWith("!") || t == "|" || t == ">" ||
                t.StartsWith("|-") || t.StartsWith(">-"))
                return null;
            var flow = new FlowParser(t);
            var value = flow.ParseValue();
            return value != null && flow.AtEnd() ? value : null;
        }
    }

    private sealed class FlowParser(string text)
    {
        private int _pos;

        public bool AtEnd()
        {
            SkipSpacesAndComment();
            return _pos >= text.Length;
        }

        private void SkipSpacesAndComment()
        {
            while (_pos < text.Length && text[_pos] == ' ') _pos++;
            if (_pos > 0 && _pos < text.Length && text[_pos] == '#' &&
                text[_pos - 1] == ' ')
                _pos = text.Length;
        }

        public SubYaml? ParseValue()
        {
            SkipSpacesAndComment();
            if (_pos >= text.Length) return new Scalar("");
            switch (text[_pos])
            {
                case '{': return ParseFlowMap();
                case '[': return ParseFlowSeq();
                case '"':
                case '\'':
                    var quoted = ParseQuoted();
                    return quoted == null
                        ? null
                        : new Scalar(quoted, ForceString: true);
                default: return ParsePlain();
            }
        }

        private SubYaml? ParseFlowMap()
        {
            _pos++; // {
            var fields = new Dictionary<string, SubYaml>();
            while (true)
            {
                SkipSpacesAndComment();
                if (_pos < text.Length && text[_pos] == '}')
                {
                    _pos++;
                    return new Mapping(fields);
                }
                string key;
                if (_pos < text.Length &&
                    (text[_pos] == '"' || text[_pos] == '\''))
                {
                    var quoted = ParseQuoted();
                    if (quoted == null) return null;
                    key = quoted;
                }
                else
                {
                    var start = _pos;
                    while (_pos < text.Length && text[_pos] != ':' &&
                           text[_pos] != ',' && text[_pos] != '}')
                        _pos++;
                    key = text[start.._pos].Trim();
                }
                SkipSpacesAndComment();
                if (_pos >= text.Length || text[_pos] != ':') return null;
                _pos++;
                var value = ParseValue();
                if (value == null) return null;
                if (key.Length > 0 && !fields.ContainsKey(key))
                    fields[key] = value;
                SkipSpacesAndComment();
                if (_pos < text.Length && text[_pos] == ',')
                    _pos++;
                else if (_pos >= text.Length || text[_pos] != '}')
                    return null;
            }
        }

        private SubYaml? ParseFlowSeq()
        {
            _pos++; // [
            var items = new List<SubYaml>();
            while (true)
            {
                SkipSpacesAndComment();
                if (_pos < text.Length && text[_pos] == ']')
                {
                    _pos++;
                    return new Seq(items);
                }
                var value = ParseValue();
                if (value == null) return null;
                items.Add(value);
                SkipSpacesAndComment();
                if (_pos < text.Length && text[_pos] == ',')
                    _pos++;
                else if (_pos >= text.Length || text[_pos] != ']')
                    return null;
            }
        }

        private string? ParseQuoted()
        {
            var quote = text[_pos];
            _pos++;
            var sb = new StringBuilder();
            while (_pos < text.Length)
            {
                var c = text[_pos];
                if (quote == '"' && c == '\\' && _pos + 1 < text.Length)
                {
                    var next = text[_pos + 1];
                    sb.Append(next switch
                    {
                        'n' => '\n',
                        't' => '\t',
                        _ => next,
                    });
                    _pos += 2;
                }
                else if (c == quote)
                {
                    if (quote == '\'' && _pos + 1 < text.Length &&
                        text[_pos + 1] == '\'')
                    {
                        sb.Append('\'');
                        _pos += 2;
                    }
                    else
                    {
                        _pos++;
                        return sb.ToString();
                    }
                }
                else
                {
                    sb.Append(c);
                    _pos++;
                }
            }
            return null;
        }

        private SubYaml ParsePlain()
        {
            var start = _pos;
            while (_pos < text.Length && text[_pos] != ',' &&
                   text[_pos] != '}' && text[_pos] != ']')
                _pos++;
            var value = text[start.._pos].Trim();
            var comment = value.IndexOf(" #", StringComparison.Ordinal);
            if (comment >= 0) value = value[..comment].Trim();
            return new Scalar(value);
        }
    }

    private static List<RawEntry> ParseClashRawProxies(string yaml)
    {
        var all = YamlLines(yaml);
        var start = all.FindIndex(l =>
            l.Indent == 0 && l.Content.StartsWith("proxies:"));
        if (start < 0) return new List<RawEntry>();
        var rest = all[start].Content["proxies:".Length..].Trim();
        if (rest.Length > 0)
        {
            // Flow-style proxies on one line: proxies: [{...}, {...}]
            if (YamlSubsetParser.ParseInline(rest) is not Seq flow)
                return new List<RawEntry>();
            return flow.Items
                .Select(item => item is Mapping map
                    ? ClashRawEntry(map.Fields)
                    : null)
                .Where(e => e != null)
                .Select(e => e!)
                .ToList();
        }
        var section = new List<YamlLine>();
        for (var i = start + 1; i < all.Count; i++)
        {
            if (all[i].Indent == 0) break;
            section.Add(all[i]);
        }
        if (section.Count == 0) return new List<RawEntry>();
        var parser = new YamlSubsetParser(section);
        if (parser.ParseBlock(section[0].Indent) is not Seq root)
            return new List<RawEntry>();
        return root.Items
            .Select(item => item is Mapping map
                ? ClashRawEntry(map.Fields)
                : null)
            .Where(e => e != null)
            .Select(e => e!)
            .ToList();
    }

    private static RawEntry? ClashRawEntry(Dictionary<string, SubYaml> fields)
    {
        // No Trim: fingerprint inputs must match the display
        // parser byte-for-byte, including quoted inner spaces.
        string? ScalarOf(string key) =>
            fields.TryGetValue(key, out var v) && v is Scalar s
                ? s.Value
                : null;
        var name = ScalarOf("name");
        if (string.IsNullOrWhiteSpace(name)) return null;
        var verbatim = ScalarOf("type")?.ToLowerInvariant();
        if (string.IsNullOrWhiteSpace(verbatim)) return null;
        // Same fingerprint inputs as AccountSync.ParseNodes so
        // display and raw align node-for-node (verbatim type, not
        // the normalised protocol).
        var id = Fingerprint(name, verbatim,
            ScalarOf("server") ?? "", ScalarOf("port") ?? "");
        return new RawEntry(id, name, BuildRawProxy(fields));
    }

    // ---------- URI list raw proxies ----------

    private static string PercentDecode(string text)
    {
        if (!text.Contains('%')) return text.Replace('+', ' ');
        var bytes = new List<byte>();
        var i = 0;
        while (i < text.Length)
        {
            var c = text[i];
            if (c == '%' && i + 2 < text.Length &&
                int.TryParse(text.Substring(i + 1, 2),
                    System.Globalization.NumberStyles.HexNumber,
                    System.Globalization.CultureInfo.InvariantCulture,
                    out var hex))
            {
                bytes.Add((byte)hex);
                i += 3;
                continue;
            }
            var length = char.IsHighSurrogate(c) && i + 1 < text.Length &&
                         char.IsLowSurrogate(text[i + 1])
                ? 2
                : 1;
            bytes.AddRange(Encoding.UTF8.GetBytes(text.Substring(i, length)));
            i += length;
        }
        return Encoding.UTF8.GetString(bytes.ToArray());
    }

    private static Dictionary<string, string> ParseQuery(string query)
    {
        var output = new Dictionary<string, string>();
        if (string.IsNullOrWhiteSpace(query)) return output;
        foreach (var pair in query.Split('&'))
        {
            if (string.IsNullOrWhiteSpace(pair)) continue;
            var eq = pair.IndexOf('=');
            var key = PercentDecode(eq >= 0 ? pair[..eq] : pair);
            var value = PercentDecode(eq >= 0 ? pair[(eq + 1)..] : "");
            if (!output.ContainsKey(key)) output[key] = value;
        }
        return output;
    }

    /// <summary>Split host:port honouring [ipv6]:port.</summary>
    private static (string Host, int Port)? SplitHostPort(string authority)
    {
        string host;
        string portText;
        if (authority.StartsWith("["))
        {
            var close = authority.IndexOf(']');
            if (close < 0) return null;
            host = authority[1..close];
            var rest = authority[(close + 1)..];
            if (!rest.StartsWith(":")) return null;
            portText = rest[1..];
        }
        else
        {
            var colon = authority.LastIndexOf(':');
            if (colon <= 0) return null;
            host = authority[..colon];
            portText = authority[(colon + 1)..];
        }
        if (!int.TryParse(portText, out var port) ||
            string.IsNullOrWhiteSpace(host) || port is < 1 or > 65535)
            return null;
        return (PercentDecode(host), port);
    }

    private static Scalar Str(string value) => new(value, ForceString: true);
    private static Scalar Bool(bool value) => new(value ? "true" : "false");
    private static Scalar Num(int value) => new(value.ToString());

    private static void TransportOpts(
        Dictionary<string, SubYaml> fields, string? network,
        Dictionary<string, string> query, string server)
    {
        switch (network?.ToLowerInvariant())
        {
            case "ws":
            {
                fields["network"] = Str("ws");
                var headers = new Dictionary<string, SubYaml>();
                var host = query.GetValueOrDefault("host") ?? server;
                if (!string.IsNullOrWhiteSpace(host))
                    headers["Host"] = Str(host);
                var opts = new Dictionary<string, SubYaml>();
                if (query.TryGetValue("path", out var path))
                    opts["path"] = Str(path);
                if (headers.Count > 0) opts["headers"] = new Mapping(headers);
                if (query.TryGetValue("maxEarlyData", out var early) &&
                    int.TryParse(early, out var earlyData))
                    opts["max-early-data"] = Num(earlyData);
                if (query.TryGetValue("earlyDataHeaderName", out var headerName))
                    opts["early-data-header-name"] = Str(headerName);
                if (opts.Count > 0) fields["ws-opts"] = new Mapping(opts);
                break;
            }
            case "grpc":
            {
                fields["network"] = Str("grpc");
                var service = query.GetValueOrDefault("serviceName") ??
                              query.GetValueOrDefault("service-name");
                if (!string.IsNullOrWhiteSpace(service))
                    fields["grpc-opts"] = new Mapping(new Dictionary<string, SubYaml>
                    {
                        ["grpc-service-name"] = Str(service),
                    });
                break;
            }
            case "h2":
            {
                fields["network"] = Str("h2");
                var opts = new Dictionary<string, SubYaml>();
                if (query.TryGetValue("path", out var path))
                    opts["path"] = Str(path);
                if (query.TryGetValue("host", out var host))
                    opts["host"] = new Seq(new List<SubYaml> { Str(host) });
                if (opts.Count > 0) fields["h2-opts"] = new Mapping(opts);
                break;
            }
            case "tcp":
            case null:
            case "":
                break;
            default:
                fields["network"] = Str(network!.ToLowerInvariant());
                break;
        }
    }

    private static void TlsFields(
        Dictionary<string, SubYaml> fields,
        Dictionary<string, string> query, bool defaultTls)
    {
        var security = query.GetValueOrDefault("security")?.ToLowerInvariant();
        var tls = security is "tls" or "reality" ||
                  query.GetValueOrDefault("tls") == "1" ||
                  string.Equals(query.GetValueOrDefault("tls"), "true",
                      StringComparison.OrdinalIgnoreCase) ||
                  (defaultTls && security != "none");
        if (tls) fields["tls"] = Bool(true);
        var sni = query.GetValueOrDefault("sni") ??
                  query.GetValueOrDefault("peer") ??
                  query.GetValueOrDefault("servername");
        if (!string.IsNullOrWhiteSpace(sni)) fields["servername"] = Str(sni);
        if (query.GetValueOrDefault("allowInsecure") == "1" ||
            query.GetValueOrDefault("insecure") == "1" ||
            query.GetValueOrDefault("skip-cert-verify") == "true")
            fields["skip-cert-verify"] = Bool(true);
        if (query.TryGetValue("fp", out var fingerprint))
            fields["client-fingerprint"] = Str(fingerprint);
        if (query.TryGetValue("alpn", out var alpn) &&
            !string.IsNullOrWhiteSpace(alpn))
            fields["alpn"] = new Seq(PercentDecode(alpn).Split(',')
                .Select(part => (SubYaml)Str(part.Trim())).ToList());
        if (security == "reality")
        {
            var opts = new Dictionary<string, SubYaml>();
            if (query.TryGetValue("pbk", out var publicKey))
                opts["public-key"] = Str(publicKey);
            if (query.TryGetValue("sid", out var shortId))
                opts["short-id"] = Str(shortId);
            if (opts.Count > 0) fields["reality-opts"] = new Mapping(opts);
        }
    }

    /// <summary>
    /// Display identity for a URI node, computed exactly as
    /// AccountSync.ParseNodes computes it (fragment via
    /// Uri.UnescapeDataString, authority after the last '@'), so
    /// raw entries line up with display rows even where Compose's
    /// percent-decoding would differ (e.g. '+' in a name).
    /// </summary>
    private static (string DisplayName, string Authority) UriDisplayIdentity(
        string line, int schemeEnd)
    {
        var hash = line.IndexOf('#');
        var fragmentRaw = hash >= 0 ? line[(hash + 1)..] : "";
        var displayName = fragmentRaw.Length > 0
            ? Uri.UnescapeDataString(fragmentRaw)
            : "";
        var body = hash >= 0
            ? line[(schemeEnd + 3)..hash]
            : line[(schemeEnd + 3)..];
        var authority = body.Split('?')[0];
        var at = authority.LastIndexOf('@');
        if (at >= 0) authority = authority[(at + 1)..];
        if (string.IsNullOrWhiteSpace(displayName))
        {
            var hostPort = authority.Split('/')[0];
            var colon = hostPort.LastIndexOf(':');
            var host = colon > 0 ? hostPort[..colon].Trim('[', ']') : hostPort;
            var port = colon > 0 &&
                       int.TryParse(hostPort[(colon + 1)..], out var parsed)
                ? parsed
                : 0;
            displayName = port > 0 ? $"{host}:{port}" : host;
        }
        return (displayName, authority);
    }

    /// <summary>
    /// Display fields for a vmess:// URI (base64 JSON: ps/add/port),
    /// for AccountSync.ParseNodes in subscription mode. The id is
    /// computed here so display and raw can never drift apart.
    /// Null when the payload is not a usable vmess node.
    /// </summary>
    public static (string Name, string Host, int Port, string Id)?
        VmessDisplay(string line)
    {
        var schemeEnd = line.IndexOf("://", StringComparison.Ordinal);
        if (schemeEnd <= 0) return null;
        var parsed = ParseVmessPayload(line, schemeEnd);
        if (parsed == null) return null;
        var (name, host, port, id) = parsed.Value;
        return (name, host, port, id);
    }

    private static (string Name, string Host, int Port, string Id)?
        ParseVmessPayload(string line, int schemeEnd)
    {
        var hash = line.IndexOf('#');
        var body = hash >= 0
            ? line[(schemeEnd + 3)..hash]
            : line[(schemeEnd + 3)..];
        var jsonText = DecodeBase64ToString(body.Trim());
        if (jsonText == null) return null;
        JsonElement root;
        try { root = JsonDocument.Parse(jsonText).RootElement.Clone(); }
        catch { return null; }
        if (root.ValueKind != JsonValueKind.Object) return null;
        string? Field(string key)
        {
            if (!root.TryGetProperty(key, out var value)) return null;
            return value.ValueKind switch
            {
                JsonValueKind.String =>
                    string.IsNullOrWhiteSpace(value.GetString())
                        ? null
                        : value.GetString(),
                JsonValueKind.Number when value.TryGetInt64(out var n) =>
                    n.ToString(),
                JsonValueKind.Number when value.TryGetDouble(out var d) =>
                    ((long)d).ToString(),
                _ => null,
            };
        }
        var server = Field("add");
        if (server == null ||
            !int.TryParse(Field("port"), out var port) ||
            port is < 1 or > 65535)
            return null;
        var (displayName, authority) = UriDisplayIdentity(line, schemeEnd);
        var fragmentRaw = hash >= 0 ? line[(hash + 1)..] : "";
        var hasFragmentName = fragmentRaw.Length > 0 &&
            !string.IsNullOrWhiteSpace(Uri.UnescapeDataString(fragmentRaw));
        var name = hasFragmentName ? displayName : Field("ps");
        if (string.IsNullOrWhiteSpace(name)) return null;
        var id = hasFragmentName
            ? Fingerprint(name, "vmess", authority)
            : Fingerprint(name, "vmess", $"{server}:{port}");
        return (name, server, port, id);
    }

    private static RawEntry? UriRawEntry(string line)
    {
        var schemeEnd = line.IndexOf("://", StringComparison.Ordinal);
        if (schemeEnd <= 0) return null;
        var scheme = line[..schemeEnd].ToLowerInvariant();
        var protocol = NormalizeProtocol(scheme);
        var hash = line.IndexOf('#');
        var fragment = PercentDecode(hash >= 0 ? line[(hash + 1)..] : "");
        var body = hash >= 0
            ? line[(schemeEnd + 3)..hash]
            : line[(schemeEnd + 3)..];
        var (displayName, authority) = UriDisplayIdentity(line, schemeEnd);

        RawEntry? Entry(string name, Dictionary<string, SubYaml> fields) =>
            string.IsNullOrWhiteSpace(name)
                ? null
                : new RawEntry(
                    Fingerprint(displayName, scheme, authority),
                    name, BuildRawProxy(fields));

        switch (protocol)
        {
            case "vmess":
            {
                var jsonText = DecodeBase64ToString(body.Trim());
                if (jsonText == null) return null;
                JsonElement root;
                try { root = JsonDocument.Parse(jsonText).RootElement.Clone(); }
                catch { return null; }
                if (root.ValueKind != JsonValueKind.Object) return null;
                string? Field(string key)
                {
                    if (!root.TryGetProperty(key, out var value)) return null;
                    return value.ValueKind switch
                    {
                        JsonValueKind.String =>
                            string.IsNullOrWhiteSpace(value.GetString())
                                ? null
                                : value.GetString(),
                        JsonValueKind.Number when value.TryGetInt64(out var n) =>
                            n.ToString(),
                        JsonValueKind.Number when value.TryGetDouble(out var d) =>
                            ((long)d).ToString(),
                        _ => null,
                    };
                }
                var payload = ParseVmessPayload(line, schemeEnd);
                if (payload == null) return null;
                var (name, server, port, id) = payload.Value;
                var fields = new Dictionary<string, SubYaml>
                {
                    ["name"] = Str(name),
                    ["type"] = Str("vmess"),
                    ["server"] = Str(server),
                    ["port"] = Num(port),
                    ["alterId"] = Num(
                        int.TryParse(Field("aid"), out var aid) ? aid : 0),
                    ["cipher"] = Str(Field("scy") ?? "auto"),
                    ["udp"] = Bool(true),
                };
                if (Field("id") is { } uuid) fields["uuid"] = Str(uuid);
                var query = new Dictionary<string, string>();
                if (Field("host") is { } host) query["host"] = host;
                if (Field("path") is { } path) query["path"] = path;
                if (Field("sni") is { } sni) query["sni"] = sni;
                if (Field("alpn") is { } alpn) query["alpn"] = alpn;
                if (Field("tls") == "tls") query["security"] = "tls";
                TlsFields(fields, query, defaultTls: false);
                TransportOpts(fields, Field("net"), query, server);
                return new RawEntry(id, name, BuildRawProxy(fields));
            }
            case "ss":
            case "vless":
            case "trojan":
            case "hysteria2":
            case "tuic":
            {
                var query = ParseQuery(
                    body.Contains('?') ? body[(body.IndexOf('?') + 1)..] : "");
                var main = body.Split('?')[0];
                var at = main.LastIndexOf('@');
                if (at < 0) return null;
                var userInfo = main[..at];
                var endpoint = SplitHostPort(main[(at + 1)..]);
                if (endpoint == null) return null;
                var (server, port) = endpoint.Value;
                var name = !string.IsNullOrWhiteSpace(fragment)
                    ? fragment
                    : $"{server}:{port}";
                var fields = new Dictionary<string, SubYaml>
                {
                    ["name"] = Str(name),
                    ["type"] = Str(protocol),
                    ["server"] = Str(server),
                    ["port"] = Num(port),
                    ["udp"] = Bool(true),
                };
                switch (protocol)
                {
                    case "ss":
                    {
                        // SIP002: base64(method:password) or plain
                        // method:password (percent-encoded).
                        var decoded = userInfo.Contains(':')
                            ? PercentDecode(userInfo)
                            : DecodeBase64ToString(PercentDecode(userInfo));
                        if (decoded == null) return null;
                        var colon = decoded.IndexOf(':');
                        if (colon <= 0) return null;
                        fields["cipher"] = Str(decoded[..colon]);
                        fields["password"] = Str(decoded[(colon + 1)..]);
                        if (query.TryGetValue("plugin", out var plugin))
                        {
                            var parts = plugin.Split(';');
                            fields["plugin"] = Str(parts[0]);
                            var opts = new Dictionary<string, SubYaml>();
                            foreach (var part in parts.Skip(1))
                            {
                                var eq = part.IndexOf('=');
                                var k = eq >= 0 ? part[..eq] : part;
                                var v = eq >= 0 ? part[(eq + 1)..] : "";
                                if (!string.IsNullOrWhiteSpace(k))
                                    opts[k] = v.Length == 0
                                        ? Bool(true)
                                        : Str(v);
                            }
                            if (opts.Count > 0)
                                fields["plugin-opts"] = new Mapping(opts);
                        }
                        break;
                    }
                    case "vless":
                    {
                        fields["uuid"] = Str(PercentDecode(userInfo));
                        fields["encryption"] = Str(
                            query.GetValueOrDefault("encryption") ?? "none");
                        if (query.TryGetValue("flow", out var flow) &&
                            !string.IsNullOrWhiteSpace(flow))
                            fields["flow"] = Str(flow);
                        TlsFields(fields, query, defaultTls: false);
                        TransportOpts(fields,
                            query.GetValueOrDefault("type"), query, server);
                        break;
                    }
                    case "trojan":
                    {
                        fields["password"] = Str(PercentDecode(userInfo));
                        TlsFields(fields, query, defaultTls: true);
                        // Trojan carries SNI in `sni`, not servername.
                        if (fields.Remove("servername", out var servername))
                            fields["sni"] = servername;
                        TransportOpts(fields,
                            query.GetValueOrDefault("type"), query, server);
                        break;
                    }
                    case "hysteria2":
                    {
                        fields["password"] = Str(PercentDecode(userInfo));
                        if (query.TryGetValue("obfs", out var obfs))
                            fields["obfs"] = Str(obfs);
                        if (query.TryGetValue("obfs-password", out var obfsPw))
                            fields["obfs-password"] = Str(obfsPw);
                        if (query.TryGetValue("mport", out var mport))
                            fields["ports"] = Str(mport);
                        TlsFields(fields, query, defaultTls: true);
                        if (fields.Remove("servername", out var servername))
                            fields["sni"] = servername;
                        fields.Remove("tls");
                        break;
                    }
                    case "tuic":
                    {
                        var decoded = PercentDecode(userInfo);
                        var colon = decoded.IndexOf(':');
                        if (colon < 0)
                        {
                            fields["uuid"] = Str(decoded);
                        }
                        else
                        {
                            fields["uuid"] = Str(decoded[..colon]);
                            fields["password"] = Str(decoded[(colon + 1)..]);
                        }
                        if (query.TryGetValue("congestion_control", out var cc))
                            fields["congestion-controller"] = Str(cc);
                        if (query.TryGetValue("udp_relay_mode", out var relay))
                            fields["udp-relay-mode"] = Str(relay);
                        if (query.GetValueOrDefault("reduce_rtt") == "1")
                            fields["reduce-rtt"] = Bool(true);
                        TlsFields(fields, query, defaultTls: true);
                        if (fields.Remove("servername", out var servername))
                            fields["sni"] = servername;
                        fields.Remove("tls");
                        if (!fields.ContainsKey("alpn"))
                            fields["alpn"] = new Seq(
                                new List<SubYaml> { Str("h3") });
                        break;
                    }
                }
                return Entry(name, fields);
            }
            default:
            {
                // Unknown scheme: keep the display row (unsupported)
                // when it has a name; no raw config is retained.
                return string.IsNullOrWhiteSpace(fragment)
                    ? null
                    : new RawEntry(
                        Fingerprint(displayName, scheme, authority),
                        fragment, null);
            }
        }
    }

    private static List<RawEntry> ParseUriRawProxies(string text) =>
        text.Split('\n')
            .Select(raw => raw.Trim())
            .Where(line => line.Length > 0 && line.Contains("://"))
            .Select(UriRawEntry)
            .Where(entry => entry != null)
            .Select(entry => entry!)
            .Take(512)
            .ToList();

    // ---------- local projection ----------

    private static readonly HashSet<string> StringFields = new()
    {
        "name", "type", "server", "cipher", "password", "uuid", "flow",
        "servername", "sni", "network", "plugin", "encryption", "auth",
        "obfs", "obfs-password", "ports", "up", "down",
        "congestion-controller", "udp-relay-mode", "client-fingerprint",
        "fingerprint", "ip-version", "packet-encoding",
    };

    private static string YamlScalar(string key, Scalar scalar)
    {
        var value = scalar.Value;
        var plainSafe = !scalar.ForceString && !StringFields.Contains(key) &&
            (value is "true" or "false" ||
             Regex.IsMatch(value, "^-?\\d+$") ||
             Regex.IsMatch(value, "^-?\\d+\\.\\d+$"));
        return plainSafe
            ? value
            : "'" + value.Replace("'", "''") + "'";
    }

    private static void EmitYaml(
        StringBuilder sb, string key, SubYaml value, int indent)
    {
        var pad = new string(' ', indent);
        switch (value)
        {
            case Scalar scalar:
                sb.Append(pad).Append(key).Append(": ")
                    .Append(YamlScalar(key, scalar)).Append('\n');
                break;
            case Seq seq when seq.Items.All(i => i is Scalar):
                sb.Append(pad).Append(key).Append(": [")
                    .Append(string.Join(", ", seq.Items
                        .Select(i => YamlScalar(key, (Scalar)i))))
                    .Append("]\n");
                break;
            case Seq seq:
                sb.Append(pad).Append(key).Append(":\n");
                foreach (var item in seq.Items)
                    if (item is Scalar itemScalar)
                        sb.Append(pad).Append("  - ")
                            .Append(YamlScalar(key, itemScalar)).Append('\n');
                break;
            case Mapping mapping:
                sb.Append(pad).Append(key).Append(":\n");
                foreach (var (k, v) in mapping.Fields)
                    EmitYaml(sb, k, v, indent + 2);
                break;
        }
    }

    // Split-routing rules come from the user's persisted rule
    // list (rule drawer -> SettingsStore), composed per mode by
    // SplitRules.ComposeLines (shared-core MihomoProjection
    // parity). Untouched settings reproduce the concept default
    // list exactly: global = MATCH,PROXY only; rule = enabled
    // list in order; auto = LAN direct, enabled overrides, then
    // domestic-direct built-ins; fallback MATCH last.
    private static List<string> SplitRules(string mode) =>
        Services.SplitRules.ComposeLines(mode,
            SettingsStore.Current.EffectiveRules,
            SettingsStore.Current.FallbackAction);

    /// <summary>
    /// Build the helper Projection JSON for one subscription node.
    /// The client generates the whole single-node Mihomo config
    /// itself: the proxy server is pinned to the already-resolved
    /// endpoint IP (the helper bypass-route target), TLS SNI / WS
    /// Host keep the original hostname, split routing is expressed
    /// as mode: rule with explicit rules (global = MATCH,PROXY,
    /// never Mihomo's native global selector), and no
    /// subscription-controlled top-level key can appear. The helper
    /// re-validates every part of this shape on engine.startLocal.
    /// </summary>
    private static string BuildProjection(
        RawProxy raw, string endpointIp, string splitMode, bool killSwitch)
    {
        var fields = new Dictionary<string, SubYaml>
        {
            ["name"] = Str("FlyLinkSubNode"),
            ["type"] = Str(raw.Protocol),
            ["server"] = Str(endpointIp),
            ["port"] = Num(raw.Port),
        };
        foreach (var (key, value) in raw.Fields)
        {
            if (key is "name" or "type" or "server" or "port") continue;
            fields[key] = value;
        }
        if (!IsIpLiteral(raw.Server))
        {
            // Preserve TLS identity / CDN routing that the original
            // hostname carried before pinning the server to its IP.
            var tlsOn = fields.TryGetValue("tls", out var tlsValue) &&
                        tlsValue is Scalar tlsScalar &&
                        string.Equals(tlsScalar.Value, "true",
                            StringComparison.OrdinalIgnoreCase) ||
                        raw.Protocol is "trojan" or "hysteria2" or "tuic";
            if (tlsOn)
            {
                switch (raw.Protocol)
                {
                    case "vless":
                    case "vmess":
                        if (!fields.ContainsKey("servername") &&
                            !fields.ContainsKey("sni"))
                            fields["servername"] = Str(raw.Server);
                        break;
                    case "trojan":
                    case "hysteria2":
                    case "tuic":
                        if (!fields.ContainsKey("sni"))
                        {
                            var disableSni =
                                fields.TryGetValue("disable-sni", out var d) &&
                                d is Scalar disableScalar &&
                                string.Equals(disableScalar.Value, "true",
                                    StringComparison.OrdinalIgnoreCase);
                            if (!disableSni) fields["sni"] = Str(raw.Server);
                        }
                        break;
                }
            }
            if (fields.TryGetValue("ws-opts", out var wsValue) &&
                wsValue is Mapping wsOpts)
            {
                var headers = wsOpts.Fields.TryGetValue("headers", out var h) &&
                              h is Mapping headerMap
                    ? headerMap.Fields
                    : null;
                if (headers == null ||
                    !headers.Keys.Any(k =>
                        string.Equals(k, "Host",
                            StringComparison.OrdinalIgnoreCase)))
                {
                    var newHeaders = headers == null
                        ? new Dictionary<string, SubYaml>()
                        : new Dictionary<string, SubYaml>(headers);
                    newHeaders["Host"] = Str(raw.Server);
                    var newOpts = new Dictionary<string, SubYaml>(wsOpts.Fields)
                    {
                        ["headers"] = new Mapping(newHeaders),
                    };
                    fields["ws-opts"] = new Mapping(newOpts);
                }
            }
        }

        var yaml = new StringBuilder();
        yaml.Append("mode: rule\n");
        yaml.Append("log-level: warning\n");
        yaml.Append("ipv6: false\n");
        yaml.Append("tun:\n");
        yaml.Append("  enable: true\n");
        yaml.Append("  device: FlyLinkTun\n");
        yaml.Append("  stack: mixed\n");
        yaml.Append("  auto-route: false\n");
        yaml.Append("  auto-detect-interface: false\n");
        yaml.Append("  dns-hijack: ['any:53', 'tcp://any:53']\n");
        yaml.Append("  strict-route: false\n");
        yaml.Append("  mtu: 1400\n");
        yaml.Append("dns:\n");
        yaml.Append("  enable: true\n");
        yaml.Append("  ipv6: false\n");
        yaml.Append("  enhanced-mode: fake-ip\n");
        yaml.Append("  fake-ip-range: 198.18.0.1/16\n");
        // Backend parity (#1185): respect-rules routes the DoH
        // nameservers below through the node (MATCH,PROXY);
        // without it Mihomo dials them DIRECT, unreachable from
        // CN networks, and UDP/QUIC local resolution dies.
        // proxy-server-nameserver is the mandatory bootstrap
        // for respect-rules, pinned #DIRECT + domestic so node
        // resolution never loops through the tunnel.
        yaml.Append("  respect-rules: true\n");
        yaml.Append("  proxy-server-nameserver:\n");
        yaml.Append("    - 'https://223.5.5.5/dns-query#DIRECT'\n");
        yaml.Append("    - '119.29.29.29#DIRECT'\n");
        yaml.Append("  default-nameserver: ['1.1.1.1', '8.8.8.8']\n");
        yaml.Append("  nameserver: ['https://1.1.1.1/dns-query', 'https://8.8.8.8/dns-query']\n");
        // Backend-projection parity (A2/B5 + #1185): DIRECT-matched
        // domestic domains resolve via domestic resolvers (the DoH
        // nameservers are unreachable direct from CN networks);
        // intranet names are filtered out of fake-ip and answered
        // with an empty NOERROR (rcode://success, not REFUSED --
        // Windows retries REFUSED across servers/search suffixes,
        // the ~12s .lan/.local slow failure) so they neither leak
        // to public DoH nor get fake answers.
        yaml.Append("  direct-nameserver: ['223.5.5.5', '119.29.29.29']\n");
        yaml.Append("  direct-nameserver-follow-policy: true\n");
        yaml.Append("  fake-ip-filter:\n");
        yaml.Append("    - '+.lan'\n");
        yaml.Append("    - '+.local'\n");
        yaml.Append("    - '+.home.arpa'\n");
        yaml.Append("  nameserver-policy:\n");
        yaml.Append("    '+.lan':\n");
        yaml.Append("      - rcode://success\n");
        yaml.Append("    '+.local':\n");
        yaml.Append("      - rcode://success\n");
        yaml.Append("    '+.home.arpa':\n");
        yaml.Append("      - rcode://success\n");
        // Sniffer parity: recover the domain from SNI/Host/QUIC
        // for cached-real-IP reconnects; never sniff LAN targets.
        yaml.Append("sniffer:\n");
        yaml.Append("  enable: true\n");
        yaml.Append("  parse-pure-ip: true\n");
        yaml.Append("  force-dns-mapping: true\n");
        yaml.Append("  override-destination: true\n");
        yaml.Append("  skip-dst-address: [127.0.0.0/8, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16, 100.64.0.0/10, 224.0.0.0/4]\n");
        yaml.Append("  sniff:\n");
        yaml.Append("    HTTP:\n");
        yaml.Append("      ports: [80, 8080-8880]\n");
        yaml.Append("    TLS:\n");
        yaml.Append("      ports: [443, 8443]\n");
        yaml.Append("    QUIC:\n");
        yaml.Append("      ports: [443, 8443]\n");
        yaml.Append("proxies:\n");
        // Single proxy, indented as a list item mapping.
        var proxyYaml = new StringBuilder();
        foreach (var (key, value) in fields)
            EmitYaml(proxyYaml, key, value, 4);
        var proxyLines = proxyYaml.ToString().TrimEnd('\n').Split('\n');
        for (var i = 0; i < proxyLines.Length; i++)
        {
            if (i == 0)
                yaml.Append("  - ").Append(proxyLines[i].TrimStart()).Append('\n');
            else
                yaml.Append(proxyLines[i]).Append('\n');
        }
        yaml.Append("proxy-groups:\n");
        yaml.Append("  - name: PROXY\n");
        yaml.Append("    type: select\n");
        yaml.Append("    proxies: ['FlyLinkSubNode']\n");
        yaml.Append("rules:\n");
        foreach (var rule in SplitRules(splitMode))
            yaml.Append("  - \"").Append(rule).Append("\"\n");

        // Exact helper Projection shape (DisallowUnknownFields
        // helper-side): no extra keys may be added here. Relaxed
        // escaping matches Kotlin Json.encode (the default encoder
        // would \u0027-escape every YAML single quote; the helper
        // decodes either, but the staged bytes stay readable).
        return JsonSerializer.Serialize(new
        {
            version = 1,
            endpoint = endpointIp,
            dns = new[] { "1.1.1.1", "8.8.8.8" },
            tun = new
            {
                name = "FlyLinkTun",
                mode = "engine",
                address4 = "172.19.0.1/30",
                mtu = 1400,
            },
            killSwitch,
            allowLan = false,
            splitMode,
            engineConfig = yaml.ToString(),
        }, new JsonSerializerOptions
        {
            Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        });
    }

    // ---------- offline self-test ----------

    /// <summary>
    /// Offline known-answer check (synthetic credentials only, no
    /// network): whitelist drops dangerous keys, the projection
    /// pins the endpoint, keeps SNI, carries splitMode/killSwitch,
    /// and global mode is a single MATCH rule. Restores the
    /// previous retained store. Main shell may wire this into
    /// FLINK_SELFTEST next to AccountSync.SrpSelfTest.
    /// </summary>
    public static bool SelfTest()
    {
        Dictionary<string, RawProxy> previous = new();
        lock (Gate) previous = _rawByNodeId;
        try
        {
            const string clash =
                "proxies:\n" +
                "  - name: 香港 01\n" +
                "    type: trojan\n" +
                "    server: tj.example.com\n" +
                "    port: 443\n" +
                "    password: synthetic-pw\n" +
                "    sni: tj.example.com\n" +
                "    external-controller: 127.0.0.1:9090\n" +
                "    dialer-proxy: evil\n" +
                "  - {name: 日本 01, type: ss, server: 198.51.100.7, " +
                "port: 8388, cipher: aes-256-gcm, password: synthetic-ss}\n";
            var display = new List<AppState.NodeItem>
            {
                new()
                {
                    Id = Fingerprint("香港 01", "trojan", "tj.example.com", "443"),
                    Name = "香港 01", Protocol = "TROJAN",
                },
                new()
                {
                    Id = Fingerprint("日本 01", "ss", "198.51.100.7", "8388"),
                    Name = "日本 01", Protocol = "SS",
                },
            };
            var (connectable, _) = TryRetain(clash, display);
            if (connectable != 2) return false;
            RawProxy raw = null!;
            lock (Gate)
            {
                if (!_rawByNodeId.TryGetValue(display[0].Id, out var found))
                    return false;
                raw = found;
            }
            if (raw.Fields.ContainsKey("external-controller") ||
                raw.Fields.ContainsKey("dialer-proxy"))
                return false;
            var projection = BuildProjection(
                raw, "203.0.113.9", "auto", killSwitch: true);
            if (!projection.Contains("\"splitMode\":\"auto\"") ||
                !projection.Contains("\"killSwitch\":true") ||
                !projection.Contains("\"allowLan\":false") ||
                !projection.Contains("server: '203.0.113.9'") ||
                !projection.Contains("sni: 'tj.example.com'") ||
                projection.Contains("external-controller") ||
                projection.Contains("dialer-proxy") ||
                !projection.Contains("MATCH,PROXY") ||
                !projection.Contains("respect-rules: true") ||
                !projection.Contains(
                    "'https://223.5.5.5/dns-query#DIRECT'") ||
                !projection.Contains("'119.29.29.29#DIRECT'") ||
                projection.Contains("rcode://refused") ||
                projection.Split("rcode://success").Length != 4)
                return false;
            var global = BuildProjection(
                raw, "203.0.113.9", "global", killSwitch: false);
            if (global.Contains("DOMAIN-SUFFIX") ||
                !global.Contains("\"killSwitch\":false"))
                return false;
            var rule = BuildProjection(
                raw, "203.0.113.9", "rule", killSwitch: false);
            if (!rule.Contains("DOMAIN-SUFFIX,cn,DIRECT") ||
                !rule.Contains("IP-CIDR6,fc00::/7,DIRECT,no-resolve"))
                return false;

            const string uri =
                "trojan://synthetic-pw@203.0.113.9:443" +
                "?sni=tj.example.com#香港%20Trojan";
            var uriDisplay = new List<AppState.NodeItem>
            {
                new()
                {
                    Id = Fingerprint("香港 Trojan", "trojan", "203.0.113.9:443"),
                    Name = "香港 Trojan", Protocol = "TROJAN",
                },
            };
            if (TryRetain(uri, uriDisplay).Connectable != 1) return false;
            var wrapped = Convert.ToBase64String(Encoding.UTF8.GetBytes(uri));
            if (!DecodeArtifact(wrapped).Contains("trojan://")) return false;
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            lock (Gate) _rawByNodeId = previous;
        }
    }
}

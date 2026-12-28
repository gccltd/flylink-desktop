using System.ComponentModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;

namespace FlinkVPN.WinUI.Services;

/// <summary>Shared shell state. Real data only in production; the CI
/// capture fixture is applied only when FLINK_CAPTURE is set.</summary>
public sealed class AppState
{
    public static AppState Current { get; } = new();

    public string? Email { get; set; }
    public string? AccessToken { get; set; }
    public string? RefreshToken { get; set; }
    public string AuthKind { get; set; } = "cognito";
    public string? AccountId { get; set; }
    /// <summary>Unread message-notification count for the
    /// F-mark red dot. Null = unknown (not signed in,
    /// subscription-link sign-in, never queried, or the
    /// credential truly expired): the dot stays hidden and
    /// the tooltip names no number. Memory only, never
    /// persisted; cleared on every identity switch.</summary>
    public int? UnreadCount { get; set; }
    public DateTimeOffset? LastSync { get; set; }
    /// <summary>Chinese logic key ("未同步"/"已同步"/"同步中"/
    /// "同步失败", AccountSync contract): compared as a key, so
    /// it is never localized here; display layers map it.</summary>
    public string SyncState { get; set; } = "未同步";
    public string? PlanId { get; set; }
    private string _planName = "暂无套餐";
    public string PlanName
    {
        get => LocalizeKnown(_planName);
        set => _planName = value;
    }
    private string _planState = "—";
    public string PlanState
    {
        get => LocalizeKnown(_planState);
        set => _planState = value;
    }
    public double RemainingGb { get; set; }
    public double TotalGb { get; set; }
    public string Expiry { get; set; } = "—";
    public int MaxDevices { get; set; }
    public string UsageUpdated { get; set; } = "—";
    private string _engineState = "DISCONNECTED";
    /// <summary>Real engine state as last observed from the
    /// helper (hello/status/connect receipt), never a guess.
    /// Every change raises EngineStateChanged so pages/tray
    /// that keep a local copy cannot drift from it: the cold-
    /// start bug was HomePage painting its one Loaded-time
    /// snapshot while RestoreSession's auto-connect (or an
    /// external engine change) updated only this property,
    /// which nothing observed.</summary>
    public string EngineState
    {
        get => _engineState;
        set
        {
            if (_engineState == value) return;
            if (value == "CONNECTED")
                ConnectedSince ??= DateTimeOffset.Now;
            else
                ConnectedSince = null;
            _engineState = value;
            EngineStateChanged?.Invoke(value);
        }
    }
    public event Action<string>? EngineStateChanged;
    /// <summary>When this shell first observed CONNECTED (real
    /// local observation for the 本次连接 duration; null when
    /// disconnected or unknown).</summary>
    public DateTimeOffset? ConnectedSince { get; set; }

    public void ObserveEngineState(string state) =>
        EngineState = state;

    /// <summary>Offline state-machine check (FLINK_SELFTEST):
    /// transitions notify exactly once, repeats are silent,
    /// ConnectedSince is set on connect, kept across a repeat
    /// CONNECTED observation, and cleared on disconnect.
    /// Restores the previous state.</summary>
    public static bool SelfTest()
    {
        var s = Current;
        var previous = s._engineState;
        var previousSince = s.ConnectedSince;
        var seen = new List<string>();
        void Handler(string state) => seen.Add(state);
        s.EngineStateChanged += Handler;
        try
        {
            s._engineState = "UNKNOWN";
            s.ConnectedSince = null;
            s.ObserveEngineState("DISCONNECTED");
            s.ObserveEngineState("DISCONNECTED");
            s.ObserveEngineState("CONNECTED");
            var since = s.ConnectedSince;
            s.ObserveEngineState("CONNECTED");
            var kept = since != null && s.ConnectedSince == since;
            s.ObserveEngineState("BUSY");
            var cleared = s.ConnectedSince == null;
            s.ObserveEngineState("ENGINE_DOWN");
            s.ObserveEngineState("DISCONNECTED");
            return kept && cleared && seen.SequenceEqual(new[]
            {
                "DISCONNECTED", "CONNECTED", "BUSY",
                "ENGINE_DOWN", "DISCONNECTED",
            });
        }
        finally
        {
            s.EngineStateChanged -= Handler;
            s._engineState = previous;
            s.ConnectedSince = previousSince;
        }
    }

    public string ConnectedDurationText =>
        ConnectedSince is { } since
            ? (DateTimeOffset.Now - since).ToString(@"hh\:mm\:ss")
            : "";
    // Seeded from persisted settings so the first paint after
    // a cold start already names the selected node; the first
    // sync re-resolves both against the live node list.
    public string SelectedNodeId { get; set; } =
        SettingsStore.Current.SelectedNodeId;
    private string _selectedNodeName =
        string.IsNullOrEmpty(SettingsStore.Current.SelectedNodeName)
            ? "自动推荐"
            : SettingsStore.Current.SelectedNodeName;
    public string SelectedNodeName
    {
        get => LocalizeKnown(_selectedNodeName);
        set => _selectedNodeName = value;
    }

    // Display strings the shell itself produces (plan names and
    // states from AccountSync, the auto-select label), in both
    // languages. A value matching either side displays in the
    // current UI language; anything else (a server-provided plan
    // label or node name) is returned unchanged.
    private static readonly (string Zh, string En)[] KnownText =
    {
        ("暂无套餐", "No plan"),
        ("套餐待确认", "Plan to be confirmed"),
        ("年度套餐", "Annual plan"),
        ("基础月付", "Basic monthly"),
        ("标准月付", "Standard monthly"),
        ("7 天订阅", "7-day plan"),
        ("月付套餐", "Monthly plan"),
        ("订阅套餐", "Subscription plan"),
        ("待确认", "To be confirmed"),
        ("生效中", "Active"),
        ("已到期", "Expired"),
        ("未生效", "Not yet active"),
        ("已停用", "Disabled"),
        ("流量已用完", "Data used up"),
        ("自动推荐", "Auto (recommended)"),
        ("渲染夹具套餐", "Capture fixture plan"),
    };

    // Region names AccountSync.RegionOf produces (same table),
    // so nodes parsed under one language redraw in the other.
    private static readonly (string Zh, string En)[] KnownRegions =
    {
        ("未知地区", "Unknown region"),
        ("中国香港", "Hong Kong"), ("香港", "Hong Kong"),
        ("台湾", "Taiwan"), ("日本", "Japan"),
        ("新加坡", "Singapore"), ("韩国", "South Korea"),
        ("美国", "United States"), ("英国", "United Kingdom"),
        ("德国", "Germany"), ("法国", "France"),
        ("荷兰", "Netherlands"), ("加拿大", "Canada"),
        ("澳大利亚", "Australia"), ("澳洲", "Australia"),
        ("中国", "China"), ("印度", "India"),
        ("泰国", "Thailand"), ("越南", "Vietnam"),
        ("马来西亚", "Malaysia"), ("菲律宾", "Philippines"),
        ("印度尼西亚", "Indonesia"), ("印尼", "Indonesia"),
        ("俄罗斯", "Russia"), ("土耳其", "Turkey"),
        ("阿联酋", "UAE"), ("迪拜", "UAE"),
        ("意大利", "Italy"), ("西班牙", "Spain"),
        ("瑞士", "Switzerland"), ("瑞典", "Sweden"),
        ("波兰", "Poland"), ("巴西", "Brazil"),
        ("墨西哥", "Mexico"), ("新西兰", "New Zealand"),
        ("爱尔兰", "Ireland"), ("芬兰", "Finland"),
        ("挪威", "Norway"), ("丹麦", "Denmark"),
        ("奥地利", "Austria"), ("葡萄牙", "Portugal"),
        ("希腊", "Greece"), ("以色列", "Israel"),
        ("阿根廷", "Argentina"), ("南非", "South Africa"),
        ("澳门", "Macau"),
    };

    private static string LocalizeKnown(string value) =>
        LocalizeFrom(KnownText, value);

    internal static string LocalizeRegion(string value) =>
        LocalizeFrom(KnownRegions, value);

    private static string LocalizeFrom(
        (string Zh, string En)[] pairs, string value)
    {
        foreach (var (zh, en) in pairs)
            if (value == zh || value == en)
                return SettingsStore.Tr(zh, en);
        return value;
    }
    public string SelectedProtocol { get; set; } = "";
    public string Mode { get; set; } = "auto"; // auto|global|rule
    public List<NodeItem> Nodes { get; } = new();
    public bool IsSignedIn => !string.IsNullOrEmpty(AccessToken) || AuthKind == "sublink" && Email != null;

    public sealed class NodeItem : INotifyPropertyChanged
    {
        public event PropertyChangedEventHandler? PropertyChanged;
        public string Id { get; set; } = "";
        public string GrantNodeId { get; set; } = "";
        private string _region = "";
        public string Region
        {
            get => LocalizeRegion(_region);
            set => _region = value;
        }
        public string Name { get; set; } = "";
        public string Protocol { get; set; } = "";
        public string Host { get; set; } = "";
        public int Port { get; set; }
        private string _latency = "—";
        /// <summary>Measured latency text; notifies so probe
        /// results fill the row live instead of waiting for a
        /// full list rebind at the end of the whole probe.</summary>
        public string Latency
        {
            get => _latency;
            set
            {
                if (_latency == value) return;
                _latency = value;
                PropertyChanged?.Invoke(this,
                    new PropertyChangedEventArgs(nameof(Latency)));
                PropertyChanged?.Invoke(this,
                    new PropertyChangedEventArgs(nameof(LatencyBrush)));
            }
        }
        /// <summary>Compose latency colours: &lt;200ms green,
        /// &lt;400ms amber, slower/failed red, testing brand.</summary>
        public Brush LatencyBrush => new SolidColorBrush(
            int.TryParse(_latency.Replace("ms", "").Trim(), out var ms)
                ? ms < 200 ? Windows.UI.Color.FromArgb(255, 0x00, 0x87, 0x5D)
                : ms < 400 ? Windows.UI.Color.FromArgb(255, 0xB2, 0x6A, 0x00)
                : Windows.UI.Color.FromArgb(255, 0xCA, 0x45, 0x3F)
            : _latency is "测试中" or "Testing"
                ? Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)
            : _latency == "—"
                ? Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3)
                : Windows.UI.Color.FromArgb(255, 0xCA, 0x45, 0x3F));
        public string Flag { get; set; } = "🌐";
        public string DisplayName => string.IsNullOrEmpty(Region) ? Name : $"{Region} · {Name}";
        public bool Info { get; set; }
        public bool IsSaved => !Info && Id == Current.SelectedNodeId;
        public string Badge => Info ? SettingsStore.Tr("服务通知", "Service notice")
            : IsSaved ? SettingsStore.Tr("已保存", "Saved") : "";
        public Visibility BadgeVisibility =>
            Badge.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        public Brush NameBrush => new SolidColorBrush(IsSaved
            ? Windows.UI.Color.FromArgb(255,0x15,0x5C,0xFF)
            : Info ? Windows.UI.Color.FromArgb(255,0x89,0x93,0xA3)
            : SettingsStore.IsDark ? Windows.UI.Color.FromArgb(255,0xED,0xF3,0xFB) : Windows.UI.Color.FromArgb(255,0x20,0x29,0x38));
        // FlinkType.NodeName 16/600 (selected 650): SemiBold
        // either way; colour carries the saved state.
        public Windows.UI.Text.FontWeight NameWeight =>
            Microsoft.UI.Text.FontWeights.Medium;
        public Brush BadgeBrush => new SolidColorBrush(Info
            ? Windows.UI.Color.FromArgb(255,0x89,0x93,0xA3)
            : Windows.UI.Color.FromArgb(255,0x15,0x5C,0xFF));
        public Brush BadgeBorder => new SolidColorBrush(Info
            ? Windows.UI.Color.FromArgb(255,0xD8,0xE2,0xF0)
            : Windows.UI.Color.FromArgb(255,0x8F,0xB8,0xFF));
        public Brush RowBarBrush => new SolidColorBrush(IsSaved
            ? Windows.UI.Color.FromArgb(255,0x15,0x5C,0xFF)
            : Windows.UI.Color.FromArgb(0,0,0,0));
        public Brush BadgeBg => new SolidColorBrush(Info
            ? Windows.UI.Color.FromArgb(255,0xEE,0xF3,0xFB)
            : Windows.UI.Color.FromArgb(0,0,0,0));
    }

    public static void ApplyCaptureFixture()
    {
        var s = Current;
        s.Email = "fixture@example.com";
        s.AccessToken = "capture-fixture";
        s.LastSync = new DateTimeOffset(2026, 12, 23, 14, 30, 0, TimeSpan.Zero);
        s.SyncState = "已同步";
        s.PlanName = "渲染夹具套餐";
        s.PlanState = "生效中";
        s.RemainingGb = 69.84; s.TotalGb = 93.13;
        s.Expiry = "2026-01-31"; s.MaxDevices = 5; s.UsageUpdated = "2026-01-01";
        s.SelectedNodeName = "东京 01"; s.SelectedProtocol = "vless";
        s.Nodes.Clear();
        s.Nodes.Add(new() { Id = "jp1", GrantNodeId = "jp1", Region = "日本", Name = "东京 01", Protocol = "VLESS", Flag = "🇯🇵" });
        s.Nodes.Add(new() { Id = "sg1", GrantNodeId = "sg1", Region = "新加坡", Name = "01", Protocol = "TROJAN", Flag = "🇸🇬" });
        s.Nodes.Add(new() { Id = "hk1", GrantNodeId = "hk1", Region = "中国香港", Name = "01", Protocol = "VLESS", Flag = "🇭🇰" });
        s.Nodes.Add(new() { Id = "kr1", GrantNodeId = "kr1", Region = "韩国", Name = "首尔 01", Protocol = "VLESS", Flag = "🇰🇷" });
        s.Nodes.Add(new() { Id = "tw1", GrantNodeId = "tw1", Region = "台湾", Name = "台北 01", Protocol = "VLESS", Flag = "🇹🇼" });
        s.Nodes.Add(new() { Id = "us1", GrantNodeId = "us1", Region = "美国", Name = "洛杉矶 01", Protocol = "VLESS", Flag = "🇺🇸" });
        s.Nodes.Add(new() { Id = "mo1", GrantNodeId = "mo1", Region = "澳门", Name = "01", Protocol = "VLESS", Flag = "🇲🇴" });
        s.Nodes.Add(new() { Id = "info1", GrantNodeId = "info1", Region = "未知地区", Name = "渲染夹具通知", Protocol = "INFO", Flag = "🌐", Info = true });
        s.SelectedNodeId = "jp1";
        s.UnreadCount = 1; // fixture only: verify red dot renders
        s.EngineState = "DISCONNECTED";
    }
}

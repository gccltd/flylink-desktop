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
    public DateTimeOffset? LastSync { get; set; }
    public string SyncState { get; set; } = "未同步";
    public string? PlanId { get; set; }
    public string PlanName { get; set; } = "暂无套餐";
    public string PlanState { get; set; } = "—";
    public double RemainingGb { get; set; }
    public double TotalGb { get; set; }
    public string Expiry { get; set; } = "—";
    public int MaxDevices { get; set; }
    public string UsageUpdated { get; set; } = "—";
    public string EngineState { get; set; } = "DISCONNECTED";
    /// <summary>When this shell first observed CONNECTED (real
    /// local observation for the 本次连接 duration; null when
    /// disconnected or unknown).</summary>
    public DateTimeOffset? ConnectedSince { get; set; }

    public void ObserveEngineState(string state)
    {
        if (state == "CONNECTED" && EngineState != "CONNECTED")
            ConnectedSince ??= DateTimeOffset.Now;
        if (state != "CONNECTED") ConnectedSince = null;
        EngineState = state;
    }

    public string ConnectedDurationText =>
        ConnectedSince is { } since
            ? (DateTimeOffset.Now - since).ToString(@"hh\:mm\:ss")
            : "";
    public string SelectedNodeId { get; set; } = "";
    public string SelectedNodeName { get; set; } = "自动推荐";
    public string SelectedProtocol { get; set; } = "";
    public string Mode { get; set; } = "auto"; // auto|global|rule
    public List<NodeItem> Nodes { get; } = new();
    public bool IsSignedIn => !string.IsNullOrEmpty(AccessToken) || AuthKind == "sublink" && Email != null;

    public sealed class NodeItem : INotifyPropertyChanged
    {
        public event PropertyChangedEventHandler? PropertyChanged;
        public string Id { get; set; } = "";
        public string GrantNodeId { get; set; } = "";
        public string Region { get; set; } = "";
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
            : _latency == "测试中"
                ? Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)
            : _latency == "—"
                ? Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3)
                : Windows.UI.Color.FromArgb(255, 0xCA, 0x45, 0x3F));
        public string Flag { get; set; } = "🌐";
        public string DisplayName => string.IsNullOrEmpty(Region) ? Name : $"{Region} · {Name}";
        public bool Info { get; set; }
        public bool IsSaved => !Info && Id == Current.SelectedNodeId;
        public string Badge => Info ? "服务通知" : IsSaved ? "已保存" : "";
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
        s.EngineState = "DISCONNECTED";
    }
}

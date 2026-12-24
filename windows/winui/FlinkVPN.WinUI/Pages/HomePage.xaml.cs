using System.Net;
using System.Net.Http;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;
    private ulong _lastRx, _lastTx;
    private bool _hasSample;
    private static readonly HttpClient _http = MakeHttp();
    private int _exitIpGen;
    private Storyboard? _breath;
    private string? _latencyProbeKey;
    private static HttpClient MakeHttp()
    {
        var http = new HttpClient { Timeout = TimeSpan.FromSeconds(6) };
        http.DefaultRequestHeaders.UserAgent.ParseAdd(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) FlinkVPN-WinUI");
        http.DefaultRequestHeaders.Accept.ParseAdd("text/plain");
        return http;
    }
    private readonly DispatcherTimer _tick = new()
        { Interval = TimeSpan.FromSeconds(1) };
    public HomePage()
    {
        InitializeComponent();
        UpCurve.CurveColor = Windows.UI.Color.FromArgb(255, 0xA3, 0x5C, 0xFF);
        _tick.Tick += async (_, _) =>
        {
            if (_connected)
            {
                StatusTimer.Text = AppState.Current.ConnectedDurationText;
                await SampleTrafficAsync();
            }
        };
        Loaded += async (_, _) =>
        {
            ApplyAccount(); await RefreshStatusAsync(); _tick.Start();
        };
        Unloaded += (_, _) => { _tick.Stop(); _breath?.Stop(); };
    }
    private void ApplyAccount()
    {
        var s = AppState.Current;
        var node = s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId);
        NodeText.Text = node?.DisplayName ?? s.SelectedNodeName;
        NodeSub.Text = string.IsNullOrEmpty(s.SelectedProtocol) ? "已选择" : $"{s.SelectedProtocol} · 已选择";
        NodeFlag.Code = node?.Flag ?? node?.Region;
        TrafficText.Inlines.Clear();
        if (s.TotalGb > 0)
        {
            
            TrafficText.Inlines.Add(new Run
            {
                Text = $"{s.RemainingGb:0.00} GB",
                FontSize = 18,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = new SolidColorBrush(
                    Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)),
            });
            TrafficText.Inlines.Add(new Run { Text = $" / {s.TotalGb:0.00} GB" });
        }
        else TrafficText.Inlines.Add(new Run { Text = "—" });
        TrafficBar.Value = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
        PlanText.Text = s.TotalGb > 0 ? $"{s.PlanName} · {s.Expiry} 到期" : "";
        LatencyText.Text = node?.Latency ?? "— ms";
        PaintLatency(node?.Latency);
        LatencyText2.Text = node?.Latency ?? "—";
        EnsureLatency(node);
        ProtoText.Text = string.IsNullOrEmpty(s.SelectedProtocol) ? "—" : s.SelectedProtocol.ToUpperInvariant();
        AutoReconnectToggle.IsOn = SettingsStore.Current.AutoConnect;
        PaintMode();
    }
    // Home latency must be a real measured ms, not "—":
    // probe the selected node once per selection/connection
    // when no measured value exists yet (Yi).
    private void EnsureLatency(AppState.NodeItem? node)
    {
        if (node == null || string.IsNullOrEmpty(node.Host)) return;
        if (node.Latency?.EndsWith(" ms") == true) return;
        var key = node.Id + "|" + _connected;
        if (_latencyProbeKey == key) return;
        _latencyProbeKey = key;
        LatencyText.Text = "测试中";
        _ = Task.Run(async () =>
        {
            var result = await LatencyProbe.ProbeNodeAsync(node);
            DispatcherQueue.TryEnqueue(() =>
            {
                if (AppState.Current.SelectedNodeId != node.Id) return;
                LatencyText.Text = result;
                LatencyText2.Text = result;
                PaintLatency(result);
            });
        });
    }
    private async Task RefreshStatusAsync()
    {
        if (!string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE")))
        { ApplyState(AppState.Current.EngineState); return; }
        try
        {
            var state = MainWindow.Ipc.IsConnected
                ? await MainWindow.Ipc.StatusAsync()
                : (await MainWindow.Ipc.ConnectAsync()).EngineState;
            ApplyState(state);
        }
        catch (Exception ex)
        {
            StatusCapsuleText.Text = "引擎服务未运行";
            ShowInfo(InfoBarSeverity.Warning, ex.Message);
        }
    }
    private void ApplyState(string state)
    {
        AppState.Current.ObserveEngineState(state);
        _connected = state == "CONNECTED";
        StatusCapsuleText.Text = state switch { "CONNECTED" => "已连接", "BUSY" => "连接中…", "DISCONNECTED" => "未连接", _ => "状态未知" };
        StatusDot.Fill = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0x16, 0xA7, 0x79)
            : state == "BUSY"
                ? Windows.UI.Color.FromArgb(255, 0xD9, 0x7A, 0x06)
                : Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3));
        StatusTimer.Text = _connected
            ? AppState.Current.ConnectedDurationText : "";
        // Yi 2026-12-24: blue while disconnected/connecting,
        // green once connected (halo + ring follow).
        var (top, bottom, halo) = _connected
            ? (Windows.UI.Color.FromArgb(255, 0x2E, 0xD3, 0xA3),
               Windows.UI.Color.FromArgb(255, 0x0E, 0x9F, 0x6E),
               Windows.UI.Color.FromArgb(0x99, 0x2E, 0xD3, 0xA3))
            : (Windows.UI.Color.FromArgb(255, 0x3D, 0x9B, 0xFF),
               Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF),
               Windows.UI.Color.FromArgb(0x99, 0x7F, 0xB8, 0xFF));
        PowerButton.Background = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(0, 1),
            GradientStops =
            {
                new GradientStop { Color = top, Offset = 0 },
                new GradientStop { Color = bottom, Offset = 1 },
            },
        };
        PowerHalo.Fill = new RadialGradientBrush
        {
            GradientStops =
            {
                new GradientStop { Color = halo, Offset = 0 },
                new GradientStop
                {
                    Color = Windows.UI.Color.FromArgb(0,
                        halo.R, halo.G, halo.B),
                    Offset = 1,
                },
            },
        };
        PowerRing.Stroke = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0x9F, 0xE3, 0xC8)
            : Windows.UI.Color.FromArgb(255, 0xB9, 0xD4, 0xF5));
        StartBreathing(_connected);
        if (_connected)
            EnsureLatency(AppState.Current.Nodes.FirstOrDefault(
                n => n.Id == AppState.Current.SelectedNodeId));
        MainWindow.Instance?.RefreshFooter();
        if (_connected) _ = RefreshExitIpAsync();
        else { _exitIpGen++; ExitIpText.Text = "未连接"; ExitIpSub.Text = "连接后显示真实出口"; _hasSample = false; DownCurve.Clear(); UpCurve.Clear(); SetSpeed(DownSpeed, 0); SetSpeed(UpSpeed, 0); }
        PowerButton.BorderBrush = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0xD9, 0xF7, 0xEA)
            : Windows.UI.Color.FromArgb(255, 0xEA, 0xF4, 0xFF));
    }

    // Power halo breathing: ~2.8s soft cycle (opacity + scale,
    // auto-reverse), stronger when connected, faint when not.
    // Two lightweight property animations; hover/press feedback
    // on the button itself is untouched.
    private void StartBreathing(bool connected)
    {
        _breath?.Stop();
        var scale = new ScaleTransform();
        PowerHalo.RenderTransform = scale;
        var ringScale = new ScaleTransform();
        PowerRing.RenderTransform = ringScale;
        var dur = new Duration(TimeSpan.FromMilliseconds(1400));
        DoubleAnimation Anim(double from, double to) => new()
        {
            From = from, To = to, Duration = dur,
            AutoReverse = true, RepeatBehavior = RepeatBehavior.Forever,
            EasingFunction = new SineEase
                { EasingMode = EasingMode.EaseInOut },
        };
        var sb = new Storyboard();
        void Add(DependencyObject target, string prop,
            DoubleAnimation a)
        {
            Storyboard.SetTarget(a, target);
            Storyboard.SetTargetProperty(a, prop);
            sb.Children.Add(a);
        }
        Add(PowerHalo, "Opacity",
            Anim(connected ? 0.55 : 0.22, connected ? 1.0 : 0.45));
        var haloTo = connected ? 1.13 : 1.05;
        Add(scale, "ScaleX", Anim(1.0, haloTo));
        Add(scale, "ScaleY", Anim(1.0, haloTo));
        Add(PowerRing, "Opacity",
            Anim(connected ? 0.45 : 0.3, connected ? 0.95 : 0.55));
        var ringTo = connected ? 1.045 : 1.02;
        Add(ringScale, "ScaleX", Anim(1.0, ringTo));
        Add(ringScale, "ScaleY", Anim(1.0, ringTo));
        _breath = sb;
        sb.Begin();
    }
    private async void PowerButton_Click(object sender, RoutedEventArgs e)
    {
        PowerButton.IsEnabled = false;
        try
        {
            if (_connected) ApplyState(await MainWindow.Ipc.StopEngineAsync());
            else
            {
                var result = await GrantConnect.ConnectAsync();
                ApplyState(result);
                if (result != "CONNECTED") ShowInfo(InfoBarSeverity.Warning, "连接未完成，请重试。");
            }
        }
        catch (Exception ex) { ShowInfo(InfoBarSeverity.Error, ex.Message); }
        finally { PowerButton.IsEnabled = true; ApplyAccount(); }
    }

    private async Task SampleTrafficAsync()
    {
        try
        {
            var (rx, tx) = await MainWindow.Ipc.TrafficAsync();
            if (_hasSample && rx >= _lastRx && tx >= _lastTx)
            {
                var down = rx - _lastRx; var up = tx - _lastTx;
                SetSpeed(DownSpeed, down); SetSpeed(UpSpeed, up);
                DownCurve.Push(down); UpCurve.Push(up);
            }
            _lastRx = rx; _lastTx = tx; _hasSample = true;
            DownTotal.Text = $"总下载 {FmtBytes(rx)}";
            UpTotal.Text = $"总上传 {FmtBytes(tx)}";
        }
        catch { /* engine not up yet; next tick retries */ }
    }
    // Concept仪表: big number + small unit.
    private void SetSpeed(TextBlock tb, ulong bps)
    {
        var (num, unit) = bps switch
        {
            >= 1024 * 1024 => ($"{bps / 1048576.0:0.00}", " MB/s"),
            >= 1024 => ($"{bps / 1024.0:0.0}", " KB/s"),
            _ => ($"{bps}", " B/s"),
        };
        tb.Inlines.Clear();
        tb.Inlines.Add(new Run
        {
            Text = num, FontSize = 26,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        });
        tb.Inlines.Add(new Run
        {
            Text = unit, FontSize = 14,
            Foreground = new SolidColorBrush(
                Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3)),
        });
    }
    // Latency capsule colour tiers by real measured ms; no
    // value stays grey with — (never fabricated).
    private void PaintLatency(string? latency)
    {
        var digits = new string((latency ?? "")
            .TakeWhile(c => char.IsDigit(c) || c == ' ').ToArray()).Trim();
        int? ms = int.TryParse(digits, out var v) ? v : null;
        var (bg, fg, bars) = ms switch
        {
            null => (0x1F8993A3u, 0x8993A3u, 0),
            <= 150 => (0x2616A779u, 0x0B8A5Fu, 3),
            <= 300 => (0x26D97706u, 0xB45309u, 2),
            _ => (0x26DC2626u, 0xB91C1Cu, 1),
        };
        static Windows.UI.Color C(uint argb) => Windows.UI.Color.FromArgb(
            (byte)(argb >> 24), (byte)(argb >> 16),
            (byte)(argb >> 8), (byte)argb);
        LatencyCapsule.Background = new SolidColorBrush(C(
            bg >> 24 == 0 ? bg | 0xFF000000 : bg));
        LatencyText.Foreground = new SolidColorBrush(C(fg | 0xFF000000));
        var barBrush = new SolidColorBrush(C(fg | 0xFF000000));
        var dimBrush = new SolidColorBrush(C(0x408993A3));
        SignalBar1.Fill = bars >= 1 ? barBrush : dimBrush;
        SignalBar2.Fill = bars >= 2 ? barBrush : dimBrush;
        SignalBar3.Fill = bars >= 3 ? barBrush : dimBrush;
    }
    private static string FmtBytes(ulong b) => b switch
    {
        >= 1024UL * 1024 * 1024 => $"{b / 1073741824.0:0.00} GB",
        >= 1024 * 1024 => $"{b / 1048576.0:0.0} MB",
        >= 1024 => $"{b / 1024.0:0.0} KB",
        _ => $"{b} B",
    };
    // Round17: single ipify call failed on Yi's machine
    // (获取失败 while connected). Probe several plain-text
    // endpoints in rounds with backoff; the first answer that
    // parses as a real IP wins. Nothing is fabricated: total
    // failure still shows 获取失败.
    private static readonly (string Url, bool Trace)[] ExitIpEndpoints =
    {
        ("https://www.cloudflare.com/cdn-cgi/trace", true),
        ("https://api.ipify.org", false),
        ("https://icanhazip.com", false),
        ("https://checkip.amazonaws.com", false),
    };
    private async Task RefreshExitIpAsync()
    {
        var gen = ++_exitIpGen;
        ExitIpText.Text = "获取中…";
        ExitIpSub.Text = "正在查询真实出口";
        // Let the tunnel settle before the first probe so the
        // answer reflects the exit, not the pre-connect route.
        await Task.Delay(1500);
        foreach (var backoffMs in new[] { 0, 2000, 4000, 8000 })
        {
            if (backoffMs > 0) await Task.Delay(backoffMs);
            foreach (var (url, trace) in ExitIpEndpoints)
            {
                if (!_connected || gen != _exitIpGen) return;
                var ip = await ProbeExitIpAsync(url, trace);
                if (ip == null) continue;
                if (!_connected || gen != _exitIpGen) return;
                ExitIpText.Text = ip;
                var node = AppState.Current.Nodes.FirstOrDefault(
                    n => n.Id == AppState.Current.SelectedNodeId);
                ExitIpSub.Text = node != null ? node.DisplayName : "真实出口";
                return;
            }
        }
        if (_connected && gen == _exitIpGen)
        {
            ExitIpText.Text = "获取失败";
            ExitIpSub.Text = "出口 IP 查询未返回";
        }
    }
    private static async Task<string?> ProbeExitIpAsync(string url, bool trace)
    {
        try
        {
            using var cts = new CancellationTokenSource(
                TimeSpan.FromSeconds(5));
            var body = await _http.GetStringAsync(url, cts.Token);
            string? candidate = null;
            if (trace)
            {
                foreach (var line in body.Split('\n'))
                    if (line.StartsWith("ip=", StringComparison.Ordinal))
                        candidate = line[3..].Trim();
            }
            else candidate = body.Trim();
            return candidate != null
                && IPAddress.TryParse(candidate, out var parsed)
                ? parsed.ToString() : null;
        }
        catch { return null; }
    }
    private void CopyIp_Click(object sender, RoutedEventArgs e)
    {
        var pkg = new Windows.ApplicationModel.DataTransfer.DataPackage();
        pkg.SetText(ExitIpText.Text);
        Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(pkg);
        ShowInfo(InfoBarSeverity.Success, "出口 IP 已复制");
    }
    private void Mode_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button b && b.Tag is string mode)
        {
            SettingsStore.Current.Mode = mode;
            AppState.Current.Mode = mode;
            SettingsStore.Save();
            PaintMode();
            ShowInfo(InfoBarSeverity.Informational, "分流模式已保存，下次连接生效");
        }
    }
    private void PaintMode()
    {
        var mode = SettingsStore.Current.Mode;
        var dark = ActualTheme == ElementTheme.Dark;
        foreach (var (btn, key) in new[] { (ModeGlobal, "global"), (ModeRule, "rule"), (ModeAuto, "auto") })
        {
            var on = mode == key;
            // Round17 concept: grey track, selected segment blue,
            // unselected transparent on the track.
            btn.Background = on
                ? new SolidColorBrush(
                    Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF))
                : new SolidColorBrush(Microsoft.UI.Colors.Transparent);
            btn.Foreground = new SolidColorBrush(on
                ? Microsoft.UI.Colors.White
                : dark
                    ? Windows.UI.Color.FromArgb(255, 0xC7, 0xD5, 0xE8)
                    : Windows.UI.Color.FromArgb(255, 0x3A, 0x46, 0x58));
            btn.FontWeight = on
                ? Microsoft.UI.Text.FontWeights.SemiBold
                : Microsoft.UI.Text.FontWeights.Normal;
        }
    }
    private void AutoReconnect_Toggled(object sender, RoutedEventArgs e)
    {
        SettingsStore.Current.AutoConnect = AutoReconnectToggle.IsOn;
        SettingsStore.Save();
    }
    private void SwitchNode_Click(object sender, RoutedEventArgs e) => MainWindow.Instance?.Navigate("nodes");
    private async void ManagePlan_Click(object sender, RoutedEventArgs e) =>
        await Windows.System.Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/#portal=dashboard"));
    private void ShowInfo(InfoBarSeverity sev, string msg) =>
        MainWindow.ShowToast(sev, msg);
}

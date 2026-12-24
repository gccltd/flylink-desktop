using System.Net.Http;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;
    private ulong _lastRx, _lastTx;
    private bool _hasSample;
    private static readonly HttpClient _http = new() { Timeout = TimeSpan.FromSeconds(8) };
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
        Unloaded += (_, _) => _tick.Stop();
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
            TrafficText.Inlines.Add(new Run { Text = "剩余 " });
            TrafficText.Inlines.Add(new Run
            {
                Text = $"{s.RemainingGb:0.00} GB",
                FontSize = 18,
                FontWeight = Microsoft.UI.Text.FontWeights.Medium,
                Foreground = new SolidColorBrush(
                    Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)),
            });
            TrafficText.Inlines.Add(new Run { Text = $" / {s.TotalGb:0.00} GB" });
        }
        else TrafficText.Inlines.Add(new Run { Text = "剩余 —" });
        TrafficBar.Value = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
        PlanText.Text = s.TotalGb > 0 ? $"{s.PlanName} · {s.Expiry} 到期" : "";
        LatencyText.Text = node?.Latency ?? "— ms";
        LatencyText2.Text = node?.Latency ?? "—";
        ProtoText.Text = string.IsNullOrEmpty(s.SelectedProtocol) ? "—" : s.SelectedProtocol.ToUpperInvariant();
        AutoReconnectToggle.IsOn = SettingsStore.Current.AutoConnect;
        PaintMode();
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
        PowerButton.Background = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(0, 1),
            GradientStops =
            {
                new GradientStop
                {
                    Color = _connected
                        ? Windows.UI.Color.FromArgb(255, 0x2E, 0xD3, 0xA6)
                        : Windows.UI.Color.FromArgb(255, 0x4D, 0xA3, 0xFF),
                    Offset = 0,
                },
                new GradientStop
                {
                    Color = _connected
                        ? Windows.UI.Color.FromArgb(255, 0x0B, 0xA3, 0x6E)
                        : Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF),
                    Offset = 1,
                },
            },
        };
        if (_connected) _ = RefreshExitIpAsync();
        else { ExitIpText.Text = "未连接"; ExitIpSub.Text = "连接后显示真实出口"; _hasSample = false; DownCurve.Clear(); UpCurve.Clear(); DownSpeed.Text = "0 KB/s"; UpSpeed.Text = "0 KB/s"; }
        PowerButton.BorderBrush = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0xD8, 0xF5, 0xE9)
            : Windows.UI.Color.FromArgb(255, 0xEA, 0xF4, 0xFF));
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
                DownSpeed.Text = FmtSpeed(down); UpSpeed.Text = FmtSpeed(up);
                DownCurve.Push(down); UpCurve.Push(up);
            }
            _lastRx = rx; _lastTx = tx; _hasSample = true;
            DownTotal.Text = $"总下载 {FmtBytes(rx)}";
            UpTotal.Text = $"总上传 {FmtBytes(tx)}";
        }
        catch { /* engine not up yet; next tick retries */ }
    }
    private static string FmtSpeed(ulong bps) => bps switch
    {
        >= 1024 * 1024 => $"{bps / 1048576.0:0.00} MB/s",
        >= 1024 => $"{bps / 1024.0:0.0} KB/s",
        _ => $"{bps} B/s",
    };
    private static string FmtBytes(ulong b) => b switch
    {
        >= 1024UL * 1024 * 1024 => $"{b / 1073741824.0:0.00} GB",
        >= 1024 * 1024 => $"{b / 1048576.0:0.0} MB",
        >= 1024 => $"{b / 1024.0:0.0} KB",
        _ => $"{b} B",
    };
    private async Task RefreshExitIpAsync()
    {
        try
        {
            var ip = (await _http.GetStringAsync("https://api.ipify.org")).Trim();
            if (!_connected) return;
            ExitIpText.Text = ip;
            var node = AppState.Current.Nodes.FirstOrDefault(n => n.Id == AppState.Current.SelectedNodeId);
            ExitIpSub.Text = node != null ? node.DisplayName : "真实出口";
        }
        catch { if (_connected) { ExitIpText.Text = "获取失败"; ExitIpSub.Text = "出口 IP 查询未返回"; } }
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
        foreach (var (btn, key) in new[] { (ModeGlobal, "global"), (ModeRule, "rule"), (ModeAuto, "auto") })
        {
            var on = mode == key;
            btn.Background = new SolidColorBrush(on
                ? Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)
                : Windows.UI.Color.FromArgb(255, 0xEE, 0xF3, 0xFB));
            btn.Foreground = new SolidColorBrush(on
                ? Microsoft.UI.Colors.White
                : Windows.UI.Color.FromArgb(255, 0x20, 0x29, 0x38));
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

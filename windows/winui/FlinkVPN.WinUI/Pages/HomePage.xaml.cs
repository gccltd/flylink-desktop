using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;
    private readonly DispatcherTimer _tick = new()
        { Interval = TimeSpan.FromSeconds(1) };
    public HomePage()
    {
        InitializeComponent();
        _tick.Tick += (_, _) =>
        {
            if (_connected)
            {
                StatusSub.Text = $"本次连接 {AppState.Current.ConnectedDurationText}";
                StatusTimer.Text = AppState.Current.ConnectedDurationText;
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
            StatusText.Text = "引擎服务未运行";
            StatusSub.Text = "请确认 FlinkVPN 服务已安装并运行";
            ShowInfo(InfoBarSeverity.Warning, ex.Message);
        }
    }
    private void ApplyState(string state)
    {
        AppState.Current.ObserveEngineState(state);
        _connected = state == "CONNECTED";
        StatusText.Text = state switch { "CONNECTED" => "已连接", "BUSY" => "连接中…", "DISCONNECTED" => "未连接", _ => "状态未知" };
        StatusText.Foreground = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0x0E, 0x9F, 0x6E)
            : SettingsStore.IsDark ? Windows.UI.Color.FromArgb(255, 0xED, 0xF3, 0xFB) : Windows.UI.Color.FromArgb(255, 0x20, 0x29, 0x38));
        StatusCapsuleText.Text = StatusText.Text;
        StatusCapsuleText.Foreground = StatusText.Foreground;
        StatusDot.Fill = new SolidColorBrush(_connected
            ? Windows.UI.Color.FromArgb(255, 0x16, 0xA7, 0x79)
            : state == "BUSY"
                ? Windows.UI.Color.FromArgb(255, 0xD9, 0x7A, 0x06)
                : Windows.UI.Color.FromArgb(255, 0x89, 0x93, 0xA3));
        StatusTimer.Text = _connected
            ? AppState.Current.ConnectedDurationText : "";
        var duration = AppState.Current.ConnectedDurationText;
        StatusSub.Text = _connected
            ? (duration.Length > 0 ? $"本次连接 {duration}" : "流量已加密")
            : "点击电源按钮开始连接";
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
    private void SwitchNode_Click(object sender, RoutedEventArgs e) => MainWindow.Instance?.Navigate("nodes");
    private async void ManagePlan_Click(object sender, RoutedEventArgs e) =>
        await Windows.System.Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/#portal=dashboard"));
    private void ShowInfo(InfoBarSeverity sev, string msg) =>
        MainWindow.ShowToast(sev, msg);
}

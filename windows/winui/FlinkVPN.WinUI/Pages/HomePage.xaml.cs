using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;
    public HomePage()
    {
        InitializeComponent();
        DrawWorldMap();
        Loaded += async (_, _) => { ApplyAccount(); await RefreshStatusAsync(); };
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
                FontSize = 17,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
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
            : Windows.UI.Color.FromArgb(255, 0x20, 0x29, 0x38));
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

    /// <summary>Static dotted world map (Compose Atlas backdrop,
    /// no per-frame redraw): coarse landmass grid, one ellipse
    /// per land cell, drawn once.</summary>
    private void DrawWorldMap()
    {
        string[] rows =
        {
            "        oooo                    oo   oooooooooooooooooooooo      ",
            "     oooooooooo       o        oooooooooooooooooooooooooooooo    ",
            "   oooooooooooooo            oooooooooooooooooooooooooooooooooo  ",
            "  oooooooooooooooo          ooooooooooooooooooooooooooooooooooo ",
            "   oooooooooooooo            ooooooooooooooooooooooooooooooooo  ",
            "    oooooooooooo              ooooooooooooooooooooooooooooo     ",
            "     oooooooooo                oooooooooooooooooooooooooo       ",
            "      oooooooo                  oooooooooooooooooooooo          ",
            "       oooooo                    oooooooooooooooooooo           ",
            "        oooo                      oooooooooooooooooo    oo      ",
            "         ooo                       oooooooooooooooo             ",
            "          oo                        oooooooooooooo              ",
            "           o                         oooooooooooo        o      ",
            "          oo                          oooooooooo        ooo     ",
            "         oooo                          oooooooo        ooooo    ",
            "         ooooo                          oooooo          ooo     ",
            "          oooo                           oooo                    ",
            "           oo                             oo                     ",
        };
        var brush = new SolidColorBrush(
            Windows.UI.Color.FromArgb(255, 0xB9, 0xD9, 0xF7));
        const double cellW = 780.0 / 64;
        const double cellH = 380.0 / 18;
        for (var y = 0; y < rows.Length; y++)
        for (var x = 0; x < rows[y].Length && x < 64; x++)
        {
            if (rows[y][x] != 'o') continue;
            foreach (var (dx, dy) in new[] { (0.28, 0.30), (0.72, 0.30), (0.28, 0.72), (0.72, 0.72) })
            {
                var dot = new Ellipse { Width = 2.4, Height = 2.4, Fill = brush };
                Canvas.SetLeft(dot, x * cellW + dx * cellW - 1.2);
                Canvas.SetTop(dot, y * cellH + dy * cellH - 1.2);
                MapCanvas.Children.Add(dot);
            }
        }
        // Orbit nodes like the Compose backdrop.
        foreach (var (ox, oy) in new[] { (0.06, 0.62), (0.30, 0.86),
                     (0.63, 0.30), (0.95, 0.58) })
        {
            var halo = new Ellipse
            {
                Width = 14, Height = 14,
                Fill = new SolidColorBrush(
                    Windows.UI.Color.FromArgb(70, 0x72, 0xA9, 0xFF)),
            };
            Canvas.SetLeft(halo, ox * 780 - 7);
            Canvas.SetTop(halo, oy * 380 - 7);
            MapCanvas.Children.Add(halo);
            var core = new Ellipse
            {
                Width = 6, Height = 6,
                Fill = new SolidColorBrush(
                    Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF)),
            };
            Canvas.SetLeft(core, ox * 780 - 3);
            Canvas.SetTop(core, oy * 380 - 3);
            MapCanvas.Children.Add(core);
        }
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
    private async void SyncButton_Click(object sender, RoutedEventArgs e)
    {
        SyncButton.IsEnabled = false;
        try { await AccountSync.SyncAsync(); ApplyAccount(); ShowInfo(InfoBarSeverity.Success, "订阅已同步。"); }
        catch (Exception ex) { ShowInfo(InfoBarSeverity.Error, ex.Message); }
        finally { SyncButton.IsEnabled = true; }
    }
    private void SwitchNode_Click(object sender, RoutedEventArgs e) => MainWindow.Instance?.Navigate("nodes");
    private async void ManagePlan_Click(object sender, RoutedEventArgs e) =>
        await Windows.System.Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/#portal=dashboard"));
    private void ShowInfo(InfoBarSeverity sev, string msg)
    { HomeInfo.Severity = sev; HomeInfo.Message = msg; HomeInfo.IsOpen = true; }
}

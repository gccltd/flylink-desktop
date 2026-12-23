using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class HomePage : Page
{
    private bool _connected;
    public HomePage()
    {
        InitializeComponent();
        Loaded += async (_, _) => { ApplyAccount(); await RefreshStatusAsync(); };
    }
    private void ApplyAccount()
    {
        var s = AppState.Current;
        var node = s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId);
        NodeText.Text = node?.DisplayName ?? s.SelectedNodeName;
        NodeSub.Text = string.IsNullOrEmpty(s.SelectedProtocol) ? "已选择" : $"{s.SelectedProtocol} · 已选择";
        if (node != null) NodeFlag.Text = node.Flag;
        TrafficText.Text = s.TotalGb > 0 ? $"剩余 {s.RemainingGb:0.00} GB / {s.TotalGb:0.00} GB" : "剩余 —";
        TrafficBar.Value = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
        PlanText.Text = s.TotalGb > 0 ? $"{s.PlanName} · {s.Expiry} 到期" : "";
        if (node != null) LatencyText.Text = node.Latency;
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
        AppState.Current.EngineState = state;
        _connected = state == "CONNECTED";
        StatusText.Text = state switch { "CONNECTED" => "已连接", "BUSY" => "连接中…", "DISCONNECTED" => "未连接", _ => "状态未知" };
        StatusSub.Text = _connected ? "流量已加密" : "点击电源按钮开始连接";
        PowerButton.Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(
            _connected ? Windows.UI.Color.FromArgb(255,0x12,0xB9,0x81) : Windows.UI.Color.FromArgb(255,0x15,0x5C,0xFF));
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

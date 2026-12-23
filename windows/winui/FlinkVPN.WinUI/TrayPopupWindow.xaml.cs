using FlinkVPN.WinUI.Services;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Windows.Graphics;

namespace FlinkVPN.WinUI;

public sealed partial class TrayPopupWindow : Window
{
    public event Action? OpenMainRequested;
    public event Action? SettingsRequested;
    public event Action? NodesRequested;
    public event Action? PowerRequested;
    public event Action? ExitRequested;

    public TrayPopupWindow()
    {
        InitializeComponent();
        ExtendsContentIntoTitleBar = true;
        AppWindow.Resize(new SizeInt32(360, 560));
        if (AppWindow.Presenter is OverlappedPresenter p)
        {
            p.IsResizable = false;
            p.IsMaximizable = false;
            p.IsMinimizable = false;
            p.SetBorderAndTitleBar(true, false);
        }
        AppWindow.Closing += (_, e) => { e.Cancel = true; AppWindow.Hide(); };
        Refresh();
    }

    public void Refresh()
    {
        var s = AppState.Current;
        var connected = s.EngineState == "CONNECTED";
        StatusText.Text = connected ? "已连接" : s.EngineState == "BUSY" ? "连接中…" : "未连接";
        PowerButton.Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(
            connected ? Windows.UI.Color.FromArgb(255, 0x12, 0xB9, 0x81)
                      : Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF));
        NodeName.Text = string.IsNullOrEmpty(s.SelectedNodeName)
            ? "自动推荐" : $"{(string.IsNullOrEmpty(s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId)?.Region) ? "" : s.Nodes.First(n => n.Id == s.SelectedNodeId).Region + " · ")}{s.SelectedNodeName}";
        NodeSub.Text = connected ? "已连接节点" : "已选择节点";
        var node = s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId);
        NodeFlag.Code = node?.Flag ?? node?.Region;
        StatusShield.Visibility = connected
            ? Visibility.Visible : Visibility.Collapsed;
        StatusText.Foreground = new Microsoft.UI.Xaml.Media.SolidColorBrush(
            connected ? Windows.UI.Color.FromArgb(255, 0x0E, 0x9F, 0x6E)
                      : Windows.UI.Color.FromArgb(255, 0x20, 0x29, 0x38));
        DurationText.Text = connected
            ? AppState.Current.ConnectedDurationText : "";
        TrafficText.Text = s.TotalGb > 0 ? $"{s.RemainingGb:0.00} GB / {s.TotalGb:0.00} GB" : "—";
        TrafficBar.Value = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
    }

    public void ToggleNearTray()
    {
        if (AppWindow.IsVisible) { AppWindow.Hide(); return; }
        Refresh();
        var area = DisplayArea.GetFromWindowId(AppWindow.Id, DisplayAreaFallback.Primary).WorkArea;
        AppWindow.Move(new PointInt32(area.X + area.Width - 380, area.Y + area.Height - 580));
        AppWindow.Show();
        Activate();
    }

    private void OpenMain_Click(object sender, RoutedEventArgs e)
    { AppWindow.Hide(); OpenMainRequested?.Invoke(); }
    private void Settings_Click(object sender, RoutedEventArgs e)
    { AppWindow.Hide(); SettingsRequested?.Invoke(); }
    private void Node_Click(object sender, RoutedEventArgs e)
    { AppWindow.Hide(); NodesRequested?.Invoke(); }
    private void Power_Click(object sender, RoutedEventArgs e) => PowerRequested?.Invoke();
    private void More_Click(object sender, RoutedEventArgs e) => OpenMain_Click(sender, e);
    private void Exit_Click(object sender, RoutedEventArgs e) => ExitRequested?.Invoke();
}

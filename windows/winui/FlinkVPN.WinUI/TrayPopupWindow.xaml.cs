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
        WindowChrome.ApplyIcon(this);
        // Logical size scaled by DPI (physical 360x560 was half
        // size at 200% and read as "no tray UI", Yi 2026-12-24).
        WindowChrome.ResizeLogical(this, 360, 560);
        AppWindow.IsShownInSwitchers = false;
        if (AppWindow.Presenter is OverlappedPresenter p)
        {
            p.IsResizable = false;
            p.IsMaximizable = false;
            p.IsMinimizable = false;
            p.IsAlwaysOnTop = true;
            p.SetBorderAndTitleBar(true, false);
        }
        AppWindow.Closing += (_, e) => { e.Cancel = true; HidePopup(); };
        Activated += (_, e) =>
        {
            if (e.WindowActivationState == WindowActivationState.Deactivated)
                HidePopup();
        };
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

    private DateTimeOffset _hiddenAt = DateTimeOffset.MinValue;

    private void HidePopup()
    {
        if (!AppWindow.IsVisible) return;
        AppWindow.Hide();
        _hiddenAt = DateTimeOffset.Now;
    }

    public void ToggleNearTray()
    {
        if (AppWindow.IsVisible) { HidePopup(); return; }
        // Clicking the tray icon deactivates (auto-hides) the popup
        // first; without this guard the same click reopens it and
        // left-click looks broken.
        if (DateTimeOffset.Now - _hiddenAt < TimeSpan.FromMilliseconds(300)) return;
        Refresh();
        var scale = WindowChrome.Scale(this);
        var w = (int)Math.Round(360 * scale);
        var h = (int)Math.Round(560 * scale);
        var area = DisplayArea.GetFromWindowId(AppWindow.Id, DisplayAreaFallback.Primary).WorkArea;
        AppWindow.MoveAndResize(new RectInt32(
            area.X + area.Width - w - (int)Math.Round(12 * scale),
            area.Y + area.Height - h - (int)Math.Round(12 * scale), w, h));
        AppWindow.Show();
        Activate();
    }

    private void OpenMain_Click(object sender, RoutedEventArgs e)
    { HidePopup(); OpenMainRequested?.Invoke(); }
    private void Settings_Click(object sender, RoutedEventArgs e)
    { HidePopup(); SettingsRequested?.Invoke(); }
    private void Node_Click(object sender, RoutedEventArgs e)
    { HidePopup(); NodesRequested?.Invoke(); }
    private void Power_Click(object sender, RoutedEventArgs e) => PowerRequested?.Invoke();
    private void More_Click(object sender, RoutedEventArgs e) => OpenMain_Click(sender, e);
    private void Exit_Click(object sender, RoutedEventArgs e) => ExitRequested?.Invoke();
}

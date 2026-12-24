using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class NodesPage : Page
{
    public NodesPage()
    {
        InitializeComponent();
        Loaded += (_, _) => { ApplyMode(); Bind(); };
    }
    private void Bind()
    {
        if (NodeList == null || SortBox == null) return;
        var s = AppState.Current;
        var items = s.Nodes.ToList();
        if (SortBox.SelectedIndex == 1)
            items = items.OrderBy(n => ParseLatency(n.Latency)).ToList();
        else if (SortBox.SelectedIndex == 2)
            items = items.OrderBy(n => n.DisplayName).ToList();
        NodeList.ItemsSource = items;
        CountText.Text = items.Count > 0 ? $"共 {items.Count} 个" : "";
        var keepId = (NodeList.SelectedItem as AppState.NodeItem)?.Id;
        var sel = s.Nodes.FirstOrDefault(n => n.Id == (keepId ?? s.SelectedNodeId));
        if (sel != null)
        {
            SelectedFlag.Code = sel.Flag;
            SelectedName.Text = sel.Name;
            NodeList.SelectedItem = items.FirstOrDefault(n => n.Id == sel.Id);
        }
        else SelectedName.Text = "自动推荐";
    }
    private static int ParseLatency(string v) =>
        int.TryParse(v.Replace("ms", "").Trim(), out var n) ? n : int.MaxValue;
    private void ApplyMode()
    {
        var mode = SettingsStore.Current.Mode;
        AppState.Current.Mode = mode;
        foreach (var (btn, tag) in new[] { (ModeGlobal, "global"), (ModeRule, "rule"), (ModeAuto, "auto") })
        {
            var active = tag == mode;
            btn.Background = new SolidColorBrush(active
                ? Windows.UI.Color.FromArgb(255,0x15,0x5C,0xFF)
                : Windows.UI.Color.FromArgb(0,0,0,0));
            btn.Foreground = new SolidColorBrush(active
                ? Microsoft.UI.Colors.White : Windows.UI.Color.FromArgb(255,0x20,0x29,0x38));
            // FlinkType.Tab 16/600, TabSelected 650: SemiBold both,
            // fill colour carries the selected state.
            btn.FontWeight = Microsoft.UI.Text.FontWeights.Medium;
        }
    }
    private void Mode_Click(object sender, RoutedEventArgs e)
    {
        SettingsStore.Current.Mode = (sender as Button)?.Tag as string ?? "auto";
        SettingsStore.Save(); ApplyMode();
        if (AppState.Current.EngineState == "CONNECTED")
            ShowInfo("模式已保存，下次连接生效。");
    }
    private void NodeList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (NodeList.SelectedItem is AppState.NodeItem node && !node.Info)
        {
            SelectedFlag.Code = node.Flag;
            SelectedName.Text = node.Name;
        }
    }
    private async void UseNode_Click(object sender, RoutedEventArgs e)
    {
        if (NodeList.SelectedItem is not AppState.NodeItem node || node.Info)
        { ShowInfo("请先选择节点。"); return; }
        AppState.Current.SelectedNodeId = node.Id;
        AppState.Current.SelectedNodeName = node.Name;
        AppState.Current.SelectedProtocol = node.Protocol.ToLowerInvariant();
        SettingsStore.Current.SelectedNodeId = node.Id;
        SettingsStore.Save();
        if (AppState.Current.EngineState == "CONNECTED")
        {
            UseNodeButton.IsEnabled = false;
            try
            {
                await MainWindow.Ipc.StopEngineAsync();
                AppState.Current.EngineState = await GrantConnect.ConnectAsync();
            }
            catch (Exception ex)
            {
                // Stay on this page so the error is visible; engine
                // was stopped, so state must not claim CONNECTED.
                AppState.Current.ObserveEngineState("DISCONNECTED");
                ShowInfo(ex.Message);
                return;
            }
            finally { UseNodeButton.IsEnabled = true; }
        }
        MainWindow.Instance?.Navigate("home");
    }
    private async void ProbeButton_Click(object sender, RoutedEventArgs e)
    {
        ProbeButton.IsEnabled = false;
        try
        {
            await LatencyProbe.ProbeAllAsync(AppState.Current.Nodes);
            Bind();
        }
        catch (Exception ex) { ShowInfo(ex.Message); }
        finally { ProbeButton.IsEnabled = true; }
    }
    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        RefreshButton.IsEnabled = false;
        try { await AccountSync.SyncAsync(); Bind(); }
        catch (Exception ex) { ShowInfo(ex.Message); }
        finally { RefreshButton.IsEnabled = true; }
    }
    private void SortBox_SelectionChanged(object sender, SelectionChangedEventArgs e) => Bind();
    private void Rules_Click(object sender, RoutedEventArgs e) =>
        // Rule drawer not ported yet; say so instead of jumping to
        // the portal dashboard pretending it is rules.
        ShowInfo("规则编辑暂未开放，当前按所选模式（全局/规则/自动）连接。");
    private void ShowInfo(string msg)
    { NodesInfo.Severity = InfoBarSeverity.Warning; NodesInfo.Message = msg; NodesInfo.IsOpen = true; }
}

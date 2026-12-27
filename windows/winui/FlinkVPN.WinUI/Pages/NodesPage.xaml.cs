using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Data;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class NodesPage : Page
{
    private bool _busy;
    private Storyboard? _modeStoryboard;
    private List<SplitRule>? _draft;
    private string _draftFallback = "proxy";
    private bool _drawerOpen;
    private bool _languageSubscribed;
    private bool _isLoaded;
    // Use-node button label kept as a (zh, en) pair so a
    // language switch mid-action re-renders the same state.
    private (string Zh, string En) _useNodeLabel =
        ("使用此节点", "Use this node");

    public NodesPage()
    {
        InitializeComponent();
        ApplyLanguage();
        Loaded += (_, _) => Controls.DropdownChrome.Attach(this);
        Loaded += (_, _) =>
        {
            _isLoaded = true;
            if (!_languageSubscribed)
            {
                _languageSubscribed = true;
                SettingsStore.LanguageChanged += ApplyLanguage;
            }
            // Capture fixture: force a mode segment for the
            // three-state indicator review (round14), drawer
            // stays shut so the segmented control is visible.
            var captureMode = Environment.GetEnvironmentVariable("FLINK_CAPTURE_MODE");
            if (!string.IsNullOrEmpty(captureMode))
                SettingsStore.Current.Mode = captureMode;
            ApplyMode(); Bind();
            ApplyLanguage();
            // Capture fixture: drawer open for parity review.
            if (!string.IsNullOrEmpty(
                    Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
                && string.IsNullOrEmpty(captureMode))
                Rules_Click(this, new RoutedEventArgs());
        };
        ModeTrack.SizeChanged += (_, _) => ApplyMode();
        KeyDown += NodesPage_KeyDown;
        Unloaded += (_, _) =>
        {
            if (!_languageSubscribed) return;
            _languageSubscribed = false;
            SettingsStore.LanguageChanged -= ApplyLanguage;
        };
    }

    private static string Tr(string zh, string en) =>
        SettingsStore.Tr(zh, en);

    /// <summary>Re-apply every visible string in the current UI
    /// language and rebind the node list (badge/latency text
    /// goes through NodeTextConverter), so switching language
    /// takes effect at once, drawer included.</summary>
    private void ApplyLanguage()
    {
        NodesTitle.Text = Tr("节点选择", "Nodes");
        AllNodesTab.Text = Tr("全部节点", "All nodes");
        ToolTipService.SetToolTip(ProbeButton,
            Tr("测延迟", "Test latency"));
        ToolTipService.SetToolTip(RefreshButton,
            Tr("刷新节点", "Refresh nodes"));
        ModeGlobal.Content = Tr("全局", "Global");
        ModeRule.Content = Tr("规则", "Rules");
        ModeAuto.Content = Tr("自动分流", "Auto");
        SortDefaultItem.Content = Tr("默认排序", "Default sort");
        SortLatencyItem.Content = Tr("延迟优先", "Lowest latency");
        SortNameItem.Content = Tr("名称排序", "Sort by name");
        RulesButtonText.Text = Tr("管理规则", "Manage rules");
        ColRegion.Text = Tr("地区", "Region");
        ColName.Text = Tr("节点名称", "Node");
        ColProtocol.Text = Tr("协议", "Protocol");
        ColLatency.Text = Tr("延迟", "Latency");
        SavedLabel.Text = Tr("已保存", "Saved");
        UseNodeButton.Content = Tr(_useNodeLabel.Zh, _useNodeLabel.En);
        DrawerTitle.Text = Tr("分流规则", "Routing rules");
        ToolTipService.SetToolTip(DrawerCloseButton,
            Tr("关闭", "Close"));
        DrawerSub.Text = Tr("按顺序匹配，首条命中的规则生效。",
            "Rules are matched in order; the first match applies.");
        DrawerGlobalHintText.Text = Tr(
            "当前为全局模式，这些规则暂不应用；切到规则或自动分流后生效。",
            "You're in Global mode, so these rules aren't applied yet. Switch to Rules or Auto routing to use them.");
        DrawerAutoHint.Text = Tr("自动分流也会优先使用已启用的规则。",
            "Auto routing also applies your enabled rules first.");
        DrawerCancelButton.Content = Tr("取消", "Cancel");
        DrawerSaveButton.Content = Tr("保存规则", "Save rules");
        DiscardTitle.Text = Tr("放弃未保存的修改？",
            "Discard unsaved changes?");
        DiscardBody.Text = Tr(
            "规则开关的修改还没有保存，关闭后将恢复为保存前的设置。",
            "Your rule changes haven't been saved. Closing will restore the last saved settings.");
        DiscardKeepButton.Content = Tr("继续编辑", "Keep editing");
        DiscardConfirmButton.Content = Tr("放弃修改", "Discard changes");
        if (!_isLoaded)
        {
            // Pre-Loaded default so an English UI never flashes
            // the XAML Chinese placeholder; Bind() overwrites
            // with the real selection on Loaded.
            SelectedName.Text = AppState.Current.SelectedNodeName;
            return;
        }
        Bind();
        if (_drawerOpen && _draft != null) BuildDrawerRows();
    }

    private void SetUseNodeLabel(string zh, string en)
    {
        _useNodeLabel = (zh, en);
        UseNodeButton.Content = Tr(zh, en);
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
        var keepId = (NodeList.SelectedItem as AppState.NodeItem)?.Id;
        NodeList.ItemsSource = items;
        CountText.Text = items.Count > 0
            ? Tr($"共 {items.Count} 个",
                items.Count == 1 ? "1 node" : $"{items.Count} nodes")
            : "";
        var sel = s.Nodes.FirstOrDefault(n => n.Id == (keepId ?? s.SelectedNodeId));
        if (sel != null)
        {
            SelectedFlag.Code = sel.Flag;
            SelectedName.Text = sel.Name;
            NodeList.SelectedItem = items.FirstOrDefault(n => n.Id == sel.Id);
        }
        // Nodes not synced yet: keep the persisted/selected
        // name instead of flashing 自动推荐 on cold start.
        else SelectedName.Text = s.SelectedNodeName;
    }
    private static int ParseLatency(string v) =>
        int.TryParse(v.Replace("ms", "").Trim(), out var n) ? n : int.MaxValue;
    private void ApplyMode(bool animate = false)
    {
        var mode = SettingsStore.Current.Mode;
        AppState.Current.Mode = mode;
        var activeIndex = 2;
        var index = 0;
        foreach (var (btn, tag) in new[] { (ModeGlobal, "global"), (ModeRule, "rule"), (ModeAuto, "auto") })
        {
            var active = tag == mode;
            if (active) activeIndex = index;
            index++;
            btn.Foreground = new SolidColorBrush(active
                ? Microsoft.UI.Colors.White : SettingsStore.IsDark ? Windows.UI.Color.FromArgb(255,0xED,0xF3,0xFB) : Windows.UI.Color.FromArgb(255,0x20,0x29,0x38));
            btn.FontWeight = Microsoft.UI.Text.FontWeights.Medium;
        }
        // Sliding indicator (Yi round13/14): segments are equal
        // fixed width (92 + 2 spacing in XAML), so the indicator
        // is exactly one segment wide and positioned purely by
        // index. Measuring button ActualWidth let the fill bleed
        // over the neighbouring label (规则 cropped by blue).
        const double segmentWidth = 96;
        const double segmentSpacing = 2;
        var x = activeIndex * (segmentWidth + segmentSpacing);
        ModeIndicator.Width = segmentWidth;
        // Rapid clicks (Yi round14): kill any in-flight slide
        // before starting the next, otherwise overlapping
        // storyboards fight over TranslateX/Scale and the fill
        // lands cropped over the neighbouring label.
        _modeStoryboard?.Stop();
        _modeStoryboard = null;
        if (!animate)
        {
            ModeIndicatorTransform.TranslateX = x;
            ModeIndicatorTransform.ScaleX = 1;
            ModeIndicatorTransform.ScaleY = 1;
            return;
        }
        var fromX = ModeIndicatorTransform.TranslateX;
        ModeIndicatorTransform.ScaleX = 1;
        ModeIndicatorTransform.ScaleY = 1;
        var dir = Math.Sign(x - fromX);
        var sb = new Storyboard();
        var slide = new DoubleAnimationUsingKeyFrames();
        slide.KeyFrames.Add(new EasingDoubleKeyFrame
        {
            KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(150)),
            Value = x + dir * 2,
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
        });
        slide.KeyFrames.Add(new EasingDoubleKeyFrame
        {
            KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(230)),
            Value = x,
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseInOut },
        });
        Storyboard.SetTarget(slide, ModeIndicatorTransform);
        Storyboard.SetTargetProperty(slide, "TranslateX");
        sb.Children.Add(slide);
        // Impact squash on landing (kept small so the fill
        // never covers the neighbouring label mid-bounce).
        foreach (var prop in new[] { "ScaleX", "ScaleY" })
        {
            var squash = new DoubleAnimationUsingKeyFrames();
            squash.KeyFrames.Add(new EasingDoubleKeyFrame
            {
                KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(150)),
                Value = prop == "ScaleX" ? 1.02 : 0.97,
            });
            squash.KeyFrames.Add(new EasingDoubleKeyFrame
            {
                KeyTime = KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(250)),
                Value = 1.0,
                EasingFunction = new BackEase
                    { EasingMode = EasingMode.EaseOut, Amplitude = 0.6 },
            });
            Storyboard.SetTarget(squash, ModeIndicatorTransform);
            Storyboard.SetTargetProperty(squash, prop);
            sb.Children.Add(squash);
        }
        // Land exactly on the segment, whatever the bounce did.
        sb.Completed += (_, _) =>
        {
            if (_modeStoryboard != sb) return;
            _modeStoryboard = null;
            ModeIndicatorTransform.TranslateX = x;
            ModeIndicatorTransform.ScaleX = 1;
            ModeIndicatorTransform.ScaleY = 1;
        };
        _modeStoryboard = sb;
        sb.Begin();
    }
    private void Mode_Click(object sender, RoutedEventArgs e)
    {
        SettingsStore.Current.Mode = (sender as Button)?.Tag as string ?? "auto";
        SettingsStore.Save(); ApplyMode(animate: true);
        if (AppState.Current.EngineState == "CONNECTED")
            ShowInfo(Tr("模式已保存，下次连接生效。",
                "Mode saved. It will apply on the next connection."));
    }
    private void NodeList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (NodeList.SelectedItem is AppState.NodeItem node && !node.Info)
        {
            SelectedFlag.Code = node.Flag;
            SelectedName.Text = node.Name;
        }
    }
    private bool _usingNode;
    private async void UseNode_Click(object sender, RoutedEventArgs e)
    {
        if (_usingNode) return;
        if (NodeList.SelectedItem is not AppState.NodeItem node || node.Info)
        { ShowInfo(Tr("请先选择节点。", "Select a node first.")); return; }
        _usingNode = true;
        // Yi 2026-12-24: instant visible acknowledgement on
        // the button itself, never a silent click.
        var wasConnected = AppState.Current.EngineState == "CONNECTED";
        if (wasConnected) SetUseNodeLabel("切换中…", "Switching…");
        else SetUseNodeLabel("✓ 已选择", "✓ Selected");
        UseNodeButton.IsEnabled = false;
        AppState.Current.SelectedNodeId = node.Id;
        AppState.Current.SelectedNodeName = node.Name;
        AppState.Current.SelectedProtocol = node.Protocol.ToLowerInvariant();
        SettingsStore.Current.SelectedNodeId = node.Id;
        SettingsStore.Current.SelectedNodeName = node.Name;
        SettingsStore.Save();
        if (wasConnected)
        {
            try
            {
                await MainWindow.Ipc.StopEngineAsync();
                AppState.Current.EngineState = await GrantConnect.ConnectAsync();
                SetUseNodeLabel("✓ 已切换", "✓ Switched");
                ShowInfo(Tr($"已切换到 {node.Name}，连接已恢复。",
                        $"Switched to {node.Name}; connection restored."),
                    InfoBarSeverity.Success);
            }
            catch (Exception ex)
            {
                // Stay on this page so the error is visible; engine
                // was stopped, so state must not claim CONNECTED.
                AppState.Current.ObserveEngineState("DISCONNECTED");
                SetUseNodeLabel("切换失败，重试", "Switch failed — retry");
                ShowInfo(ex.Message, InfoBarSeverity.Error);
                UseNodeButton.IsEnabled = true;
                _usingNode = false;
                return;
            }
        }
        else
        {
            ShowInfo(Tr($"已选择 {node.Name}，回首页点电源即可连接。",
                    $"{node.Name} selected. Go to Home and tap the power button to connect."),
                InfoBarSeverity.Success);
        }
        // Brief hold so the ✓ state is actually seen before
        // the page changes (Yi: no silent jumps).
        await Task.Delay(450);
        SetUseNodeLabel("使用此节点", "Use this node");
        UseNodeButton.IsEnabled = true;
        _usingNode = false;
        MainWindow.Instance?.Navigate("home");
    }

    // ---------- probe / refresh feedback ----------

    private void SetBusy(bool busy)
    {
        _busy = busy;
        ProbeButton.IsEnabled = !busy;
        RefreshButton.IsEnabled = !busy;
    }

    private async void ProbeButton_Click(object sender, RoutedEventArgs e)
    {
        if (_busy) return;
        var targets = AppState.Current.Nodes.Count(n => !n.Info);
        if (targets == 0)
        {
            ShowInfo(Tr(
                "暂无可测节点，请先登录或导入订阅链接，再测延迟。",
                "No nodes to test yet. Sign in or import a subscription link first, then test latency."));
            return;
        }
        SetBusy(true);
        var toastGen = MainWindow.BeginProgressToast(
            Tr($"延迟测试中 0/{targets}…",
                $"Testing latency 0/{targets}…"));
        try
        {
            var (ok, failed, total) = await LatencyProbe.ProbeAllAsync(
                AppState.Current.Nodes,
                (done, all) => DispatcherQueue.TryEnqueue(() =>
                    MainWindow.UpdateProgressToast(toastGen,
                        Tr($"延迟测试中 {done}/{all}…",
                            $"Testing latency {done}/{all}…"))));
            // Completion capsule first (invalidates any queued
            // 16/16 progress item), rebind after: a Bind hiccup
            // must never leave the capsule stuck on 测试中.
            SetBusy(false);
            ShowInfo(failed == 0
                    ? Tr($"延迟测试完成：{ok} 个节点全部正常。",
                        $"Latency test complete: all {ok} nodes OK.")
                    : Tr($"延迟测试完成：{ok} 个正常，{failed} 个超时/失败（见每行结果）。",
                        $"Latency test complete: {ok} OK, {failed} timed out or failed (see each row)."),
                failed == 0 ? InfoBarSeverity.Success
                            : InfoBarSeverity.Warning);
            if (SortBox.SelectedIndex == 1) Bind();
        }
        catch (Exception ex)
        {
            SetBusy(false);
            ShowInfo(Tr($"延迟测试失败：{ex.Message}",
                $"Latency test failed: {ex.Message}"),
                InfoBarSeverity.Error);
        }
    }
    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        if (_busy) return;
        SetBusy(true);
        MainWindow.ShowProgressToast(Tr("同步中…", "Syncing…"));
        try
        {
            await AccountSync.SyncAsync();
            Bind();
            var count = AppState.Current.Nodes.Count;
            SetBusy(false);
            ShowInfo(Tr($"同步完成：共 {count} 个节点。",
                    $"Sync complete: {count} nodes."),
                InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            SetBusy(false);
            ShowInfo(Tr($"同步失败：{ex.Message}",
                $"Sync failed: {ex.Message}"), InfoBarSeverity.Error);
        }
    }
    private void SortBox_SelectionChanged(object sender, SelectionChangedEventArgs e) => Bind();

    // ---------- rule drawer (Compose SplitRuleDrawer parity) ----------

    private void Rules_Click(object sender, RoutedEventArgs e)
    {
        // Edit a draft copy; switches never touch saved settings
        // until 保存规则.
        _draft = SettingsStore.Current.EffectiveRules
            .Select(r => r.Clone()).ToList();
        _draftFallback = SettingsStore.Current.FallbackAction;
        DrawerGlobalHint.Visibility =
            SettingsStore.Current.Mode == "global"
                ? Visibility.Visible : Visibility.Collapsed;
        BuildDrawerRows();
        DiscardOverlay.Visibility = Visibility.Collapsed;
        DrawerOverlay.Visibility = Visibility.Visible;
        _drawerOpen = true;
        AnimateDrawer(open: true);
        DrawerPanel.Focus(FocusState.Programmatic);
    }

    private void AnimateDrawer(bool open, Action? completed = null)
    {
        var shift = new DoubleAnimation
        {
            To = open ? 0 : 470,
            Duration = new Duration(TimeSpan.FromMilliseconds(open ? 240 : 220)),
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
        };
        Storyboard.SetTarget(shift, DrawerShift);
        Storyboard.SetTargetProperty(shift, "X");
        var scrim = new DoubleAnimation
        {
            To = open ? 1 : 0,
            Duration = shift.Duration,
        };
        Storyboard.SetTarget(scrim, DrawerScrim);
        Storyboard.SetTargetProperty(scrim, "Opacity");
        var board = new Storyboard();
        board.Children.Add(shift);
        board.Children.Add(scrim);
        if (completed != null)
            board.Completed += (_, _) => completed();
        board.Begin();
    }

    private bool DraftDirty =>
        _draft != null &&
        (_draftFallback != SettingsStore.Current.FallbackAction ||
         _draft.Zip(SettingsStore.Current.EffectiveRules)
             .Any(p => p.First.Enabled != p.Second.Enabled) ||
         _draft.Count != SettingsStore.Current.EffectiveRules.Count);

    private void RequestCloseDrawer()
    {
        if (!_drawerOpen) return;
        if (DraftDirty)
        {
            DiscardOverlay.Visibility = Visibility.Visible;
            return;
        }
        CloseDrawer();
    }

    private void CloseDrawer()
    {
        _drawerOpen = false;
        DiscardOverlay.Visibility = Visibility.Collapsed;
        AnimateDrawer(open: false, completed: () =>
        {
            DrawerOverlay.Visibility = Visibility.Collapsed;
            _draft = null;
            RulesButton.Focus(FocusState.Programmatic);
        });
    }

    private void DrawerClose_Click(object sender, RoutedEventArgs e) =>
        RequestCloseDrawer();
    private void DrawerScrim_Tapped(object sender, TappedRoutedEventArgs e) =>
        RequestCloseDrawer();
    private void DrawerPanel_Tapped(object sender, TappedRoutedEventArgs e) =>
        e.Handled = true;
    private void DiscardKeep_Click(object sender, RoutedEventArgs e) =>
        DiscardOverlay.Visibility = Visibility.Collapsed;
    private void DiscardConfirm_Click(object sender, RoutedEventArgs e) =>
        CloseDrawer();

    private void NodesPage_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (!_drawerOpen || e.Key != Windows.System.VirtualKey.Escape)
            return;
        e.Handled = true;
        if (DiscardOverlay.Visibility == Visibility.Visible)
            DiscardOverlay.Visibility = Visibility.Collapsed;
        else
            RequestCloseDrawer();
    }

    private void DrawerSave_Click(object sender, RoutedEventArgs e)
    {
        if (_draft == null) return;
        SettingsStore.Current.Rules = _draft;
        SettingsStore.Current.FallbackAction = _draftFallback;
        var saved = SettingsStore.Save();
        _draft = null; // committed; close without discard confirm
        CloseDrawer();
        ShowInfo(saved
                ? AppState.Current.EngineState == "CONNECTED"
                    ? Tr("规则已保存，下次连接生效。",
                        "Rules saved. They'll apply on the next connection.")
                    : Tr("规则已保存，连接时生效。",
                        "Rules saved. They'll apply when you connect.")
                : Tr("规则保存失败，请重试。",
                    "Couldn't save rules. Please try again."),
            saved ? InfoBarSeverity.Success : InfoBarSeverity.Warning);
    }

    private void BuildDrawerRows()
    {
        DrawerRows.Children.Clear();
        if (_draft == null) return;
        var groups = SplitRules.Groups(_draft);
        for (var i = 0; i < groups.Count; i++)
        {
            var group = groups[i];
            if (i > 0) DrawerRows.Children.Add(DrawerDivider());
            var rulesCount = Tr($"{group.RuleIds.Count} 条规则",
                $"{group.RuleIds.Count} rules");
            var (label, detail, count) = group.Id switch
            {
                "domestic" => (Tr("国内域名与服务",
                        "Mainland China domains & services"),
                    Tr("微信、支付宝、淘宝等",
                        "WeChat, Alipay, Taobao, etc."),
                    rulesCount),
                "proxy-services" => ("Google · YouTube · ChatGPT",
                    Tr("国外常用服务", "Popular overseas services"),
                    rulesCount),
                "lan" => (Tr("局域网", "Local network"),
                    Tr("本机与局域网设备",
                        "This device and LAN devices"),
                    Tr($"{group.RuleIds.Count} 个网段",
                        $"{group.RuleIds.Count} subnets")),
                "geoip-cn" => (Tr("国内 IP 段",
                        "Mainland China IP ranges"),
                    Tr("需 GeoIP 数据，暂不可开启",
                        "Requires GeoIP data; can't be enabled yet"),
                    rulesCount),
                _ => (Tr("自定义规则", "Custom rules"),
                    Tr("手动添加的规则", "Rules you added manually"),
                    rulesCount),
            };
            DrawerRows.Children.Add(DrawerRow(i + 1, label, detail,
                group.Action, count, group.Enabled,
                // GeoIP can only be switched off, never on, until
                // geo data is staged in the package.
                group.CanTurnOn || group.Enabled,
                enabled =>
                {
                    SplitRules.SetGroupEnabled(_draft!, group.Id, enabled);
                }));
        }
        DrawerRows.Children.Add(DrawerDivider());
        DrawerRows.Children.Add(DrawerRow(groups.Count + 1,
            Tr("其余流量（兜底）", "All other traffic (fallback)"),
            Tr("未命中以上规则的流量",
                "Traffic that matches no rule above"),
            _draftFallback, "", _draftFallback == "proxy", true,
            viaNode => _draftFallback = viaNode ? "proxy" : "direct"));
    }

    // Drawer rows are built in code, so theme colours are picked
    // here (same pattern as the mode buttons above). Hardcoded
    // light values left pale chips/dividers on the dark drawer.
    private static SolidColorBrush ThemeBrush(
        (byte R, byte G, byte B) light, (byte R, byte G, byte B) dark)
    {
        var c = SettingsStore.IsDark ? dark : light;
        return new SolidColorBrush(
            Windows.UI.Color.FromArgb(255, c.R, c.G, c.B));
    }

    private static Border DrawerDivider() => new()
    {
        Height = 1,
        Background = ThemeBrush((0xDC, 0xE6, 0xF2), (0x26, 0x36, 0x4C)),
    };

    private static Grid DrawerRow(int index, string label, string detail,
        string action, string count, bool isOn, bool switchEnabled,
        Action<bool> onChange)
    {
        var direct = action == "direct";
        var grid = new Grid
        {
            Padding = new Thickness(0, 16, 0, 16),
            ColumnDefinitions =
            {
                new ColumnDefinition { Width = GridLength.Auto },
                new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) },
                new ColumnDefinition { Width = GridLength.Auto },
            },
        };
        var badge = new Border
        {
            Width = 26, Height = 26, CornerRadius = new CornerRadius(13),
            Background = ThemeBrush((0xEA, 0xF2, 0xFF), (0x1D, 0x33, 0x52)),
            VerticalAlignment = VerticalAlignment.Top,
            Child = new TextBlock
            {
                Text = index.ToString(), FontSize = 13,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                Foreground = ThemeBrush((0x15, 0x5C, 0xFF), (0x7F, 0xB2, 0xFF)),
            },
        };
        grid.Children.Add(badge);

        var texts = new StackPanel { Margin = new Thickness(14, 0, 14, 0) };
        texts.Children.Add(new TextBlock
        {
            Text = label, FontSize = 16, FontWeight =
                Microsoft.UI.Text.FontWeights.Medium,
            TextTrimming = TextTrimming.CharacterEllipsis,
        });
        if (detail.Length > 0)
            texts.Children.Add(new TextBlock
            {
                Text = detail, FontSize = 13,
                Margin = new Thickness(0, 2, 0, 0),
                Foreground = ThemeBrush((0x89, 0x93, 0xA3), (0x9F, 0xB0, 0xC3)),
                TextTrimming = TextTrimming.CharacterEllipsis,
            });
        var chipRow = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 10,
            Margin = new Thickness(0, 6, 0, 0),
        };
        chipRow.Children.Add(new Border
        {
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(8, 2, 8, 2),
            Background = direct
                ? ThemeBrush((0xE3, 0xF5, 0xEC), (0x12, 0x35, 0x28))
                : ThemeBrush((0xEA, 0xF2, 0xFF), (0x1D, 0x33, 0x52)),
            Child = new TextBlock
            {
                Text = direct ? Tr("直连", "Direct")
                              : Tr("走节点", "Via node"),
                FontSize = 12,
                Foreground = direct
                    ? ThemeBrush((0x00, 0x87, 0x5D), (0x4A, 0xDE, 0x80))
                    : ThemeBrush((0x15, 0x5C, 0xFF), (0x7F, 0xB2, 0xFF)),
            },
        });
        if (count.Length > 0)
            chipRow.Children.Add(new TextBlock
            {
                Text = count, FontSize = 13,
                VerticalAlignment = VerticalAlignment.Center,
                Foreground = ThemeBrush((0x89, 0x93, 0xA3), (0x9F, 0xB0, 0xC3)),
            });
        texts.Children.Add(chipRow);
        Grid.SetColumn(texts, 1);
        grid.Children.Add(texts);

        var toggle = new ToggleSwitch
        {
            IsOn = isOn,
            IsEnabled = switchEnabled,
            OnContent = "", OffContent = "",
            VerticalAlignment = VerticalAlignment.Center,
        };
        toggle.Toggled += (_, _) => onChange(toggle.IsOn);
        Grid.SetColumn(toggle, 2);
        grid.Children.Add(toggle);
        return grid;
    }

    private void ShowInfo(string msg,
        InfoBarSeverity severity = InfoBarSeverity.Warning)
    {
        MainWindow.ShowToast(severity, msg);
    }
}

/// <summary>Node-row badge/latency text: the values come from
/// AppState/probe as Chinese state words （已保存/服务通知/
/// 测试中/超时） or measured ms; map the state words to the UI
/// language. Server-provided region/node names are bound
/// directly and never pass through here.</summary>
public sealed class NodeTextConverter : IValueConverter
{
    public object Convert(object value, Type targetType,
        object parameter, string language) =>
        value as string switch
        {
            "已保存" => SettingsStore.Tr("已保存", "Saved"),
            "服务通知" => SettingsStore.Tr("服务通知", "Service notice"),
            "测试中" => SettingsStore.Tr("测试中", "Testing…"),
            "超时" => SettingsStore.Tr("超时", "Timed out"),
            _ => value,
        };

    public object ConvertBack(object value, Type targetType,
        object parameter, string language) =>
        throw new NotImplementedException();
}

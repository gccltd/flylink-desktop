using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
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

    public NodesPage()
    {
        InitializeComponent();
        Loaded += (_, _) => Controls.DropdownChrome.Attach(this);
        Loaded += (_, _) =>
        {
            // Capture fixture: force a mode segment for the
            // three-state indicator review (round14), drawer
            // stays shut so the segmented control is visible.
            var captureMode = Environment.GetEnvironmentVariable("FLINK_CAPTURE_MODE");
            if (!string.IsNullOrEmpty(captureMode))
                SettingsStore.Current.Mode = captureMode;
            ApplyMode(); Bind();
            // Capture fixture: drawer open for parity review.
            if (!string.IsNullOrEmpty(
                    Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
                && string.IsNullOrEmpty(captureMode))
                Rules_Click(this, new RoutedEventArgs());
        };
        ModeTrack.SizeChanged += (_, _) => ApplyMode();
        KeyDown += NodesPage_KeyDown;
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
    private bool _usingNode;
    private async void UseNode_Click(object sender, RoutedEventArgs e)
    {
        if (_usingNode) return;
        if (NodeList.SelectedItem is not AppState.NodeItem node || node.Info)
        { ShowInfo("请先选择节点。"); return; }
        _usingNode = true;
        // Yi 2026-12-24: instant visible acknowledgement on
        // the button itself, never a silent click.
        var wasConnected = AppState.Current.EngineState == "CONNECTED";
        UseNodeButton.Content = wasConnected ? "切换中…" : "✓ 已选择";
        UseNodeButton.IsEnabled = false;
        AppState.Current.SelectedNodeId = node.Id;
        AppState.Current.SelectedNodeName = node.Name;
        AppState.Current.SelectedProtocol = node.Protocol.ToLowerInvariant();
        SettingsStore.Current.SelectedNodeId = node.Id;
        SettingsStore.Save();
        if (wasConnected)
        {
            try
            {
                await MainWindow.Ipc.StopEngineAsync();
                AppState.Current.EngineState = await GrantConnect.ConnectAsync();
                UseNodeButton.Content = "✓ 已切换";
                ShowInfo($"已切换到 {node.Name}，连接已恢复。",
                    InfoBarSeverity.Success);
            }
            catch (Exception ex)
            {
                // Stay on this page so the error is visible; engine
                // was stopped, so state must not claim CONNECTED.
                AppState.Current.ObserveEngineState("DISCONNECTED");
                UseNodeButton.Content = "切换失败，重试";
                ShowInfo(ex.Message, InfoBarSeverity.Error);
                UseNodeButton.IsEnabled = true;
                _usingNode = false;
                return;
            }
        }
        else
        {
            ShowInfo($"已选择 {node.Name}，回首页点电源即可连接。",
                InfoBarSeverity.Success);
        }
        // Brief hold so the ✓ state is actually seen before
        // the page changes (Yi: no silent jumps).
        await Task.Delay(450);
        UseNodeButton.Content = "使用此节点";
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
            ShowInfo("暂无可测节点，请先登录或导入订阅链接，再测延迟。");
            return;
        }
        SetBusy(true);
        var toastGen = MainWindow.BeginProgressToast(
            $"延迟测试中 0/{targets}…");
        try
        {
            var (ok, failed, total) = await LatencyProbe.ProbeAllAsync(
                AppState.Current.Nodes,
                (done, all) => DispatcherQueue.TryEnqueue(() =>
                    MainWindow.UpdateProgressToast(toastGen,
                        $"延迟测试中 {done}/{all}…")));
            // Completion capsule first (invalidates any queued
            // 16/16 progress item), rebind after: a Bind hiccup
            // must never leave the capsule stuck on 测试中.
            SetBusy(false);
            ShowInfo(failed == 0
                    ? $"延迟测试完成：{ok} 个节点全部正常。"
                    : $"延迟测试完成：{ok} 个正常，{failed} 个超时/失败（见每行结果）。",
                failed == 0 ? InfoBarSeverity.Success
                            : InfoBarSeverity.Warning);
            if (SortBox.SelectedIndex == 1) Bind();
        }
        catch (Exception ex)
        {
            SetBusy(false);
            ShowInfo($"延迟测试失败：{ex.Message}", InfoBarSeverity.Error);
        }
    }
    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        if (_busy) return;
        SetBusy(true);
        MainWindow.ShowProgressToast("同步中…");
        try
        {
            await AccountSync.SyncAsync();
            Bind();
            var count = AppState.Current.Nodes.Count;
            SetBusy(false);
            ShowInfo($"同步完成：共 {count} 个节点。",
                InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            SetBusy(false);
            ShowInfo($"同步失败：{ex.Message}", InfoBarSeverity.Error);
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
                    ? "规则已保存，下次连接生效。"
                    : "规则已保存，连接时生效。"
                : "规则保存失败，请重试。",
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
            var (label, detail, count) = group.Id switch
            {
                "domestic" => ("国内域名与服务", "微信、支付宝、淘宝等",
                    $"{group.RuleIds.Count} 条规则"),
                "proxy-services" => ("Google · YouTube · ChatGPT",
                    "国外常用服务", $"{group.RuleIds.Count} 条规则"),
                "lan" => ("局域网", "本机与局域网设备",
                    $"{group.RuleIds.Count} 个网段"),
                "geoip-cn" => ("国内 IP 段", "需 GeoIP 数据，暂不可开启",
                    $"{group.RuleIds.Count} 条规则"),
                _ => ("自定义规则", "手动添加的规则",
                    $"{group.RuleIds.Count} 条规则"),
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
            "其余流量（兜底）", "未命中以上规则的流量",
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
                Text = direct ? "直连" : "走节点", FontSize = 12,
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

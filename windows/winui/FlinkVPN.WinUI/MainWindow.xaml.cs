using System.Runtime.InteropServices;
using FlinkVPN.WinUI.Pages;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Composition.SystemBackdrops;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Graphics;
using Windows.UI;
using WinRT.Interop;

namespace FlinkVPN.WinUI;

public sealed partial class MainWindow : Window
{
    public static EngineIpcClient Ipc { get; } = new();
    public static MainWindow? Instance { get; private set; }
    private TrayIcon? _tray;
    private TrayPopupWindow? _trayPopup;
    private bool _exiting;
    // Capture-only requested size in DIP (FLINK_CAPTURE_SIZE);
    // null on normal runs and unsized captures.
    private (double W, double H)? _captureDipSize;
    private readonly DispatcherTimer _toastTimer = new()
        { Interval = TimeSpan.FromSeconds(4) };

    // Toast generation: progress updates are posted to the
    // dispatcher from probe threads and can execute AFTER the
    // completion toast (Yi: capsule stuck at 延迟测试中 16/16,
    // never switched to 延迟测试完成). Every completion (and
    // every new progress run) bumps the generation; a queued
    // progress update from an older generation is dropped
    // instead of overwriting the completion capsule.
    private int _toastGeneration;
    private Microsoft.UI.Xaml.Media.Animation.Storyboard? _toastRefreshSpin;

    /// <summary>Round11 top capsule notice (replaces bottom
    /// InfoBars). Latest message wins; auto-hides.</summary>
    public static void ShowToast(InfoBarSeverity severity, string message)
    {
        if (Instance is not { } w) return;
        w._toastGeneration++;
        w.ShowToastCore(severity, message);
    }

    /// <summary>Round12 (Yi): in-progress work (latency probe
    /// 16/16, sync) lives in the same top-centre capsule, not
    /// as separate page-corner text. Progress stays until the
    /// completion ShowToast replaces it in place
    /// (延迟测试中 → 延迟测试完成, 同步中 → 同步完成).
    /// Returns the run token for UpdateProgressToast.</summary>
    public static int BeginProgressToast(string message)
    {
        if (Instance is not { } w) return -1;
        var gen = ++w._toastGeneration;
        w.ShowToastCore(InfoBarSeverity.Informational, message,
            progress: true);
        return gen;
    }

    /// <summary>Progress update for a BeginProgressToast run;
    /// dropped if the run already completed (stale queued
    /// dispatcher item) or a newer toast took over.</summary>
    public static void UpdateProgressToast(int generation, string message)
    {
        if (Instance is not { } w || generation != w._toastGeneration)
            return;
        w.ShowToastCore(InfoBarSeverity.Informational, message,
            progress: true);
    }

    public static void ShowProgressToast(string message) =>
        BeginProgressToast(message);

    private void ShowToastCore(InfoBarSeverity severity, string message,
        bool progress = false)
    {
        ToastText.Text = message;
        // Centre on the content page, not the whole window:
        // the 208-wide nav pane otherwise pulls the capsule
        // left of the page centre (Yi round12). A left margin
        // equal to the pane shifts a centred element right by
        // half the pane; login (no nav) centres on the window.
        ToastCapsule.Margin = new Thickness(0, 54, 0, 0);
        ToastCapsule.RenderTransform =
            new Microsoft.UI.Xaml.Media.TranslateTransform
            { X = Nav.Visibility == Visibility.Visible ? 104 : 0 };
        ToastClose.Visibility = progress
            ? Visibility.Collapsed : Visibility.Visible;
        // Yi 2026-12-25: the blue informational dot becomes a
        // refresh icon (spinning while work is in progress);
        // success/warning/error keep their coloured dot.
        var informational = severity == InfoBarSeverity.Informational;
        ToastRefresh.Visibility = informational
            ? Visibility.Visible : Visibility.Collapsed;
        ToastDot.Visibility = informational
            ? Visibility.Collapsed : Visibility.Visible;
        _toastRefreshSpin?.Stop();
        if (informational && progress)
        {
            ToastRefresh.RenderTransform = new RotateTransform();
            var rot = new Microsoft.UI.Xaml.Media.Animation.DoubleAnimation
            {
                From = 0, To = 360,
                Duration = new Duration(TimeSpan.FromSeconds(1.2)),
                RepeatBehavior =
                    Microsoft.UI.Xaml.Media.Animation.RepeatBehavior.Forever,
            };
            Microsoft.UI.Xaml.Media.Animation.Storyboard.SetTarget(
                rot, ToastRefresh);
            Microsoft.UI.Xaml.Media.Animation.Storyboard.SetTargetProperty(
                rot, "(UIElement.RenderTransform).(RotateTransform.Angle)");
            _toastRefreshSpin =
                new Microsoft.UI.Xaml.Media.Animation.Storyboard();
            _toastRefreshSpin.Children.Add(rot);
            _toastRefreshSpin.Begin();
        }
        ToastDot.Fill = new SolidColorBrush(severity switch
        {
            InfoBarSeverity.Success => Windows.UI.Color.FromArgb(255, 0x16, 0xA7, 0x79),
            InfoBarSeverity.Warning => Windows.UI.Color.FromArgb(255, 0xD9, 0x7A, 0x06),
            InfoBarSeverity.Error => Windows.UI.Color.FromArgb(255, 0xD9, 0x2D, 0x20),
            _ => Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF),
        });
        ToastCapsule.Visibility = Visibility.Visible;
        ToastCapsule.Opacity = 1;
        _toastTimer.Stop();
        if (!progress) _toastTimer.Start();
    }

    private void ToastClose_Click(object sender, RoutedEventArgs e)
    {
        _toastTimer.Stop();
        _toastRefreshSpin?.Stop();
        ToastCapsule.Visibility = Visibility.Collapsed;
    }

    [DllImport("psapi.dll")]
    private static extern bool EmptyWorkingSet(IntPtr hProcess);
    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();
    [DllImport("user32.dll")]
    private static extern IntPtr SetWindowLongPtr(IntPtr hWnd, int nIndex, IntPtr dwNewLong);
    [DllImport("user32.dll")]
    private static extern IntPtr GetWindowLongPtr(IntPtr hWnd, int nIndex);
    [DllImport("user32.dll")]
    private static extern IntPtr CallWindowProc(IntPtr lpPrevWndFunc, IntPtr hWnd,
        uint msg, IntPtr wParam, IntPtr lParam);
    private delegate IntPtr WndProc(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);
    private WndProc? _wndProc;
    private IntPtr _prevWndProc;


    // Round20 (Yi real machine): system caption close hover
    // rendered as a red block clipped by the rounded window
    // corner. Own inset rounded caption buttons instead;
    // system title bar hidden, border/resize kept, drag via
    // a non-client caption region over the top strip.
    private void SetupCaptionButtons()
    {
        if (AppWindow.Presenter is OverlappedPresenter p)
            p.SetBorderAndTitleBar(true, false);
        RootGrid.SizeChanged += (_, _) => UpdateCaptionRegion();
        AppWindow.Changed += (_, _) => UpdateMaxGlyph();
        UpdateCaptionRegion();
        UpdateMaxGlyph();
    }

    private void UpdateCaptionRegion()
    {
        try
        {
            var scale = WindowChrome.Scale(this);
            var w = Math.Max(0, (RootGrid.ActualWidth - 308) * scale);
            var src = Microsoft.UI.Input.InputNonClientPointerSource
                .GetForWindowId(AppWindow.Id);
            src.SetRegionRects(
                Microsoft.UI.Input.NonClientRegionKind.Caption,
                new[] { new RectInt32(0, 0, (int)w, (int)(44 * scale)) });
        }
        catch { /* drag region is cosmetic; never block startup */ }
    }

    private void UpdateMaxGlyph()
    {
        var max = AppWindow.Presenter is OverlappedPresenter p
            && p.State == OverlappedPresenterState.Maximized;
        CaptionMax.Content = max ? "\uE923" : "\uE922";
        ToolTipService.SetToolTip(CaptionMax, max
            ? Tr("还原", "Restore") : Tr("最大化", "Maximize"));
    }

    private void CaptionMin_Click(object sender, RoutedEventArgs e)
    {
        if (AppWindow.Presenter is OverlappedPresenter p) p.Minimize();
    }

    private void CaptionMax_Click(object sender, RoutedEventArgs e)
    {
        if (AppWindow.Presenter is not OverlappedPresenter p) return;
        if (p.State == OverlappedPresenterState.Maximized) p.Restore();
        else p.Maximize();
        UpdateMaxGlyph();
    }

    // Self-drawn caption close (round20) must NOT call Close():
    // programmatic Close() bypasses AppWindow.Closing, so the
    // close-to-tray setting never ran and the app exited even
    // with 最小化到托盘 selected (Yi 2026-12-24). Route the
    // button through the same handler as the system close.
    private void CaptionClose_Click(object sender, RoutedEventArgs e)
        => HandleCloseRequest();

    private void HandleCloseRequest()
    {
        if (_exiting) return;
        if (SettingsStore.Current.CloseBehavior == "exit") ExitApp();
        else
        {
            AppWindow.Hide();
            // Tray-resident: return resident pages to the OS;
            // they fault back in on show.
            GC.Collect();
            EmptyWorkingSet(GetCurrentProcess());
        }
    }

    private void Caption_PointerEntered(object sender,
        Microsoft.UI.Xaml.Input.PointerRoutedEventArgs e)
    {
        if (sender is not Button b) return;
        var dark = RootGrid.ActualTheme == ElementTheme.Dark;
        if (b == CaptionClose)
        {
            b.Background = new SolidColorBrush(
                Color.FromArgb(255, 232, 17, 35));
            b.Foreground = new SolidColorBrush(Microsoft.UI.Colors.White);
        }
        else
        {
            b.Background = new SolidColorBrush(dark
                ? Color.FromArgb(255, 29, 51, 82)
                : Color.FromArgb(255, 227, 238, 255));
        }
    }

    private void Caption_PointerExited(object sender,
        Microsoft.UI.Xaml.Input.PointerRoutedEventArgs e)
    {
        if (sender is not Button b) return;
        b.Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent);
        b.ClearValue(Button.ForegroundProperty);
    }

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    /// <summary>Re-apply every shell string in the current UI
    /// language: nav, update card, account footer, upgrade
    /// entry, and the icon/caption tooltips. Dynamic footer and
    /// update-card state re-render from their current values.</summary>
    private void ApplyLanguage()
    {
        NavHome.Content = Tr("首页", "Home");
        NavNodes.Content = Tr("节点", "Nodes");
        NavAccount.Content = Tr("账户", "Account");
        NavSettings.Content = Tr("设置", "Settings");
        UpdateCardTitle.Text = Tr("发现新版本", "Update available");
        UpdateCardButton.Content = Tr("立即更新 ›", "Update now ›");
        UpgradeButton.Content = Tr("升级 Pro ›", "Upgrade to Pro ›");
        ToolTipService.SetToolTip(MessagesButton,
            Tr("消息通知", "Notifications"));
        ToolTipService.SetToolTip(CaptionMin, Tr("最小化", "Minimize"));
        ToolTipService.SetToolTip(CaptionClose, Tr("关闭", "Close"));
        UpdateMaxGlyph();
        RefreshFooter();
        if (_pendingUpdate != null) RefreshUpdateCardVersion();
    }

    /// <summary>Update-progress stage strings arrive from
    /// UpdateChecker; map the known ones for English (already
    /// localized or unknown stages pass through unchanged).</summary>
    private static string LocalizeStage(string stage) =>
        SettingsStore.IsEnglish
            ? stage switch
            {
                "正在下载更新" => "Downloading update",
                "正在校验更新" => "Verifying update",
                "正在启动安装" => "Starting installer",
                "正在静默安装，应用将自动重启" =>
                    "Installing silently; the app will restart",
                _ => stage,
            }
            : stage;

    public MainWindow()
    {
        Instance = this;
        InitializeComponent();
        _toastTimer.Tick += (_, _) =>
        {
            _toastTimer.Stop();
            _toastRefreshSpin?.Stop();
            ToastCapsule.Visibility = Visibility.Collapsed;
        };
        // No Mica/Acrylic backdrop: composition surfaces cost
        // working set; the sky gradient + wave strip carry the look.
        ExtendsContentIntoTitleBar = true;
        WindowChrome.ApplyIcon(this);
        // Logical 1120x744 DIP scaled by DPI: a raw physical
        // resize squeezed the window to half size at 200%
        // (Yi 2026-12-24). The code previously defaulted to
        // 1120x760 while the comment and concept said 744.
        // Capture-only size override (FLINK_CAPTURE_SIZE=WxH in
        // DIP) so CI/lucky can render the home page at small /
        // default / large / maximised sizes and prove the layout
        // fills the window at every height (Yi 2026-12-25).
        // Ignored unless FLINK_CAPTURE is set. The window resize
        // is best-effort (the OS clamps it to the work area);
        // CaptureAsync forces the requested DIP size on the root
        // element itself, so the render is exact even when the
        // window could not grow that large (CI runner).
        var (winW, winH) = (1120.0, 744.0);
        if (!string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FLINK_CAPTURE"))
            && Environment.GetEnvironmentVariable("FLINK_CAPTURE_SIZE") is { } sizeSpec
            && sizeSpec.Split('x') is [var wText, var hText]
            && double.TryParse(wText, out var capW) && capW >= 640
            && double.TryParse(hText, out var capH) && capH >= 480)
        {
            (winW, winH) = (capW, capH);
            _captureDipSize = (capW, capH);
        }
        WindowChrome.ResizeLogicalCentered(this, winW, winH);
        SetupCaptionButtons();
        AppWindow.Closing += (_, e) =>
        {
            if (_exiting) return;
            e.Cancel = true;
            HandleCloseRequest();
        };

        var capture = Environment.GetEnvironmentVariable("FLINK_CAPTURE");
        var capturePage = Environment.GetEnvironmentVariable("FLINK_CAPTURE_PAGE") ?? "home";
        if (!string.IsNullOrEmpty(capture))
        {
            AppState.ApplyCaptureFixture(); // incl. UnreadCount=1 fixture
        }

        ApplyLanguage();
        SettingsStore.LanguageChanged += ApplyLanguage;
        RefreshFooter();
        if (capturePage == "flags" && !string.IsNullOrEmpty(capture))
        {
            // Capture-only flag sheet (round7 flag detail review):
            // every drawn flag at node-chip and large size. Never
            // reachable without FLINK_CAPTURE set.
            Content = BuildFlagSheet();
        }
        else if (capturePage == "login" && !string.IsNullOrEmpty(capture))
            ShowLogin();
        else
        {
            Nav.SelectedItem = Nav.MenuItems[capturePage switch
            {
                "nodes" => 1, "account" => 2,
                "settings" or "dropdown" => 3, _ => 0,
            }];
            ContentFrame.Navigate(capturePage switch
            {
                "nodes" => typeof(NodesPage),
                "account" => typeof(AccountPage),
                "settings" or "dropdown" => typeof(SettingsPage),
                _ => typeof(HomePage),
            });
        }
        if (capturePage == "tray" && !string.IsNullOrEmpty(capture))
        {
            AppState.Current.EngineState = "CONNECTED";
            AppState.Current.ConnectedSince =
                DateTimeOffset.Now.AddMinutes(-18).AddSeconds(-36);
            _trayPopup = CreateTrayPopup();
            _trayPopup.Activate();
        }
        else
        {
            SetupTray();
        }

        if (!string.IsNullOrEmpty(capture) && capturePage is "home" or "nodes")
            if (capturePage == "home")
                ShowToastCore(InfoBarSeverity.Success,
                    Tr("同步完成。", "Sync complete."));
            else
                ShowToastCore(InfoBarSeverity.Informational,
                    Tr("延迟测试中 12/16…", "Testing latency 12/16…"),
                    progress: true);
        if (!string.IsNullOrEmpty(capture))
            _ = CaptureAsync(capture, capturePage == "tray" ? _trayPopup!.Content : Content);
    }

    private static UIElement BuildFlagSheet()
    {
        string[] codes =
        {
            "JP", "SG", "HK", "TW", "US", "KR", "GB", "DE", "FR", "NL",
            "CA", "AU", "NZ", "CN", "IN", "TH", "VN", "MY", "PH", "ID",
            "RU", "TR", "AE", "IT", "ES", "CH", "SE", "PL", "BR", "MX",
            "IE", "FI", "NO", "DK", "AT", "PT", "GR", "IL", "AR", "ZA",
            "MO",
        };
        var grid = new Grid
        {
            Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(
                Microsoft.UI.Colors.White),
            Padding = new Thickness(24),
            ColumnSpacing = 18,
            RowSpacing = 14,
        };
        for (var i = 0; i < 6; i++)
            grid.ColumnDefinitions.Add(new ColumnDefinition());
        for (var i = 0; i < 7; i++)
            grid.RowDefinitions.Add(new RowDefinition());
        for (var i = 0; i < codes.Length; i++)
        {
            var cell = new StackPanel { Spacing = 4 };
            cell.Children.Add(new FlinkVPN.WinUI.Controls.FlagChip
            {
                Code = codes[i], Width = 116, Height = 84,
            });
            cell.Children.Add(new TextBlock
            {
                Text = codes[i], FontSize = 13,
                HorizontalAlignment = HorizontalAlignment.Center,
            });
            Grid.SetColumn(cell, i % 6);
            Grid.SetRow(cell, i / 6);
            grid.Children.Add(cell);
        }
        return grid;
    }

    private static UIElement? FindPopupChild(DependencyObject root)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is Microsoft.UI.Xaml.Controls.Primitives.Popup { IsOpen: true, Child: { } c })
                return c;
            if (FindPopupChild(child) is { } found) return found;
        }
        return null;
    }

    private async Task CaptureAsync(string path, UIElement element)
    {
        await Task.Delay(1800);
        // Round15 dropdown review: the ComboBox popup lives
        // outside the content tree, so render the popup child
        // itself (real template, real brushes).
        if (Environment.GetEnvironmentVariable("FLINK_CAPTURE_PAGE") == "dropdown"
            && FindPopupChild(Content) is { } popupChild)
            element = popupChild;
        try
        {
            var bitmap = new Microsoft.UI.Xaml.Media.Imaging.RenderTargetBitmap();
            // Exact-size capture (Yi 2026-12-25 audit): the old
            // code rendered Actual*1.5 DIP, and RenderTargetBitmap
            // multiplies by the rasterization scale again and
            // includes child overflow (the root glow ellipses
            // spill 200-320 DIP past every edge), so the PNG was
            // neither the named size nor window-shaped: white
            // borders all round, window occupying 34-47% of the
            // image, large sizes clamped at the 4096 texture cap.
            // Now: render at exactly the DIP size -- the
            // requested FLINK_CAPTURE_SIZE forced onto the root
            // element (bypassing the OS work-area clamp on the
            // window itself), or the actual DIP size for unsized
            // captures -- with the glow spill cropped. PNG
            // pixels = DIP x rasterization scale (CI 100% ->
            // pixels == DIP; lucky 200% -> pixels == 2x DIP).
            // Facts land in a .txt sidecar.
            // Cropping needs more than Clip: RenderTargetBitmap
            // computes its render bounds from the unclipped
            // descendant bounds (measured on lucky 2026-12-25:
            // exact-size PNG, but the full glow-overflow bounds
            // squeezed inside it, window at 71%x58% surrounded
            // by transparency -- with Clip on the element and
            // with a clipped host alike; Clip crops the drawing,
            // not the bounds). So RootGrid goes in a clipped
            // host AND NeutralizeOverflowingDecor pulls every
            // spilling decorative element back inside the host
            // rect before rendering. Capture-only: the process
            // exits right after.
            var captureInfo = "";
            if (element is FrameworkElement fe)
            {
                double renderW, renderH;
                if (_captureDipSize is { } dip
                    && ReferenceEquals(fe, RootGrid))
                {
                    renderW = dip.W;
                    renderH = dip.H;
                }
                else
                {
                    renderW = fe.ActualWidth;
                    renderH = fe.ActualHeight;
                }
                if (renderW > 0 && renderH > 0)
                {
                    fe.Width = renderW;
                    fe.Height = renderH;
                    FrameworkElement renderElement = fe;
                    if (ReferenceEquals(fe, RootGrid))
                    {
                        var host = new Grid
                        {
                            Width = renderW,
                            Height = renderH,
                            Clip = new RectangleGeometry
                            {
                                Rect = new Windows.Foundation.Rect(
                                    0, 0, renderW, renderH),
                            },
                        };
                        Content = null;
                        host.Children.Add(fe);
                        Content = host;
                        renderElement = host;
                    }
                    else
                    {
                        fe.Clip = new RectangleGeometry
                        {
                            Rect = new Windows.Foundation.Rect(
                                0, 0, renderW, renderH),
                        };
                    }
                    renderElement.UpdateLayout();
                    // Reparenting reloads the tree; let layout
                    // and page Loaded handlers settle, then force
                    // a final layout pass at the exact size.
                    await Task.Delay(300);
                    renderElement.UpdateLayout();
                    var overflowInfo = "";
                    if (renderElement is Grid hostGrid)
                    {
                        try
                        {
                            overflowInfo = NeutralizeOverflowingDecor(
                                hostGrid, renderW, renderH);
                        }
                        catch (Exception nex)
                        {
                            overflowInfo =
                                "overflow-error=" + nex.GetType().Name +
                                ":" + nex.Message;
                        }
                    }
                    renderElement.UpdateLayout();
                    captureInfo =
                        $"requested-dip={_captureDipSize?.W}x{_captureDipSize?.H} " +
                        $"render-dip={renderW}x{renderH} " +
                        $"actual-dip={fe.ActualWidth}x{fe.ActualHeight} " +
                        $"rasterization-scale={fe.XamlRoot?.RasterizationScale} " +
                        overflowInfo;
                    await bitmap.RenderAsync(renderElement,
                        (int)Math.Round(renderW),
                        (int)Math.Round(renderH));
                }
                else
                    await bitmap.RenderAsync(element);
            }
            else
                await bitmap.RenderAsync(element);
            var pixels = await bitmap.GetPixelsAsync();
            using var stream = File.Create(path);
            var encoder = await Windows.Graphics.Imaging.BitmapEncoder.CreateAsync(
                Windows.Graphics.Imaging.BitmapEncoder.PngEncoderId,
                stream.AsRandomAccessStream());
            // No managed byte[] copy of the pixel buffer: the
            // app runs under a 32MB GC heap hard limit and
            // ToArray OOMs on large-window captures (lucky).
            using var softwareBitmap =
                new Windows.Graphics.Imaging.SoftwareBitmap(
                    Windows.Graphics.Imaging.BitmapPixelFormat.Bgra8,
                    bitmap.PixelWidth, bitmap.PixelHeight,
                    Windows.Graphics.Imaging.BitmapAlphaMode.Premultiplied);
            softwareBitmap.CopyFromBuffer(pixels);
            encoder.SetSoftwareBitmap(softwareBitmap);
            await encoder.FlushAsync();
            try
            {
                File.WriteAllText(path + ".txt",
                    captureInfo +
                    $" png-pixels={bitmap.PixelWidth}x{bitmap.PixelHeight}" +
                    " (png-pixels = render-dip x rasterization-scale)");
            }
            catch { }
        }
        catch (Exception ex)
        {
            // Capture is best-effort, but leave the reason next
            // to the (possibly 0-byte) PNG for CI/lucky triage.
            try { File.WriteAllText(path + ".err", ex.ToString()); }
            catch { }
        }
        // Exit AFTER the using-stream above has disposed and
        // flushed: exiting from a finally raced the file flush
        // and left 0-byte PNGs at larger window sizes on lucky.
        _exiting = true;
        Application.Current.Exit();
    }

    // Capture-only: RenderTargetBitmap expands its render
    // bounds to the union of ALL descendant bounds, so any
    // decorative element spilling past the host rect (glow
    // ellipses with negative margins, background borders and
    // the atlas overlay inset by negative margins) squeezes
    // the window into part of the PNG surrounded by
    // transparency -- measured on lucky 2026-12-25 even after
    // swapping ellipses for host-sized gradient borders (the
    // replacement borders themselves overflowed their parent
    // grid). Clip does not shrink the bounds either. So:
    // zero negative margins, cap ellipse size to the host,
    // relayout, and collapse any decorative element still
    // spilling. Returns remaining-overflow diagnostics for
    // the .txt sidecar. Capture-only: process exits after.
    private static string NeutralizeOverflowingDecor(
        Grid host, double hostW, double hostH)
    {
        for (var pass = 0; pass < 3; pass++)
        {
            var elements = new List<FrameworkElement>();
            CollectElements(host, elements);
            var changed = false;
            foreach (var el in elements)
            {
                // Only our own decorative elements: touching
                // NavigationView template internals (some carry
                // negative margins by design) crashes XAML with
                // E_INVALIDARG (lucky 2026-12-25).
                if (ReferenceEquals(el, host)
                    || el.ActualWidth <= 0 || el.ActualHeight <= 0
                    || el.Visibility != Visibility.Visible
                    || !(el is Microsoft.UI.Xaml.Shapes.Ellipse
                         || el is Border
                         || el.GetType().Name == "AtlasOverlay"))
                    continue;
                Windows.Foundation.Rect bounds;
                try
                {
                    bounds = el.TransformToVisual(host)
                        .TransformBounds(new Windows.Foundation.Rect(
                            0, 0, el.ActualWidth, el.ActualHeight));
                }
                catch { continue; }
                if (bounds.X >= -0.5 && bounds.Y >= -0.5
                    && bounds.X + bounds.Width <= hostW + 0.5
                    && bounds.Y + bounds.Height <= hostH + 0.5)
                    continue;
                var m = el.Margin;
                if (m.Left < 0 || m.Top < 0
                    || m.Right < 0 || m.Bottom < 0)
                {
                    el.Margin = new Thickness(
                        Math.Max(0, m.Left), Math.Max(0, m.Top),
                        Math.Max(0, m.Right), Math.Max(0, m.Bottom));
                    changed = true;
                }
                if (el is Microsoft.UI.Xaml.Shapes.Ellipse)
                {
                    if (el.ActualWidth > hostW) el.Width = hostW;
                    if (el.ActualHeight > hostH) el.Height = hostH;
                    changed = true;
                }
                if (pass == 2 && !el.IsHitTestVisible)
                {
                    el.Visibility = Visibility.Collapsed;
                    changed = true;
                }
            }
            host.UpdateLayout();
            if (!changed) break;
        }
        // Diagnostics: anything still outside the host rect.
        var rest = new List<FrameworkElement>();
        CollectElements(host, rest);
        var notes = new List<string>();
        foreach (var el in rest)
        {
            if (ReferenceEquals(el, host)
                || el.ActualWidth <= 0 || el.ActualHeight <= 0
                || el.Visibility != Visibility.Visible)
                continue;
            try
            {
                var b = el.TransformToVisual(host)
                    .TransformBounds(new Windows.Foundation.Rect(
                        0, 0, el.ActualWidth, el.ActualHeight));
                if (b.X < -0.5 || b.Y < -0.5
                    || b.X + b.Width > hostW + 0.5
                    || b.Y + b.Height > hostH + 0.5)
                    notes.Add(
                        $"{el.GetType().Name}@{b.X:0},{b.Y:0}," +
                        $"{b.Width:0}x{b.Height:0}");
            }
            catch { }
            if (notes.Count >= 8) break;
        }
        return notes.Count == 0
            ? "overflow=none"
            : "overflow=" + string.Join(";", notes);
    }

    private static void CollectElements(
        DependencyObject root, List<FrameworkElement> into)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is FrameworkElement fe) into.Add(fe);
            CollectElements(child, into);
        }
    }

    private void SetupTray()
    {
        try
        {
            var hwnd = WindowNative.GetWindowHandle(this);
            _wndProc = (h, msg, w, l) =>
            {
                if (_tray != null && _tray.HandleMessage(msg, w, l)) return IntPtr.Zero;
                return CallWindowProc(_prevWndProc, h, msg, w, l);
            };
            _prevWndProc = SetWindowLongPtr(hwnd, -4,
                Marshal.GetFunctionPointerForDelegate(_wndProc));
            var icon = Path.Combine(AppContext.BaseDirectory, "Assets", "flinkvpn.ico");
            _tray = new TrayIcon(hwnd, icon);
            // Yi round 10: left click opens the main window,
            // right click toggles the mini popup above the tray.
            // (Power/settings/exit all live in the popup, so the
            // old native right-click menu is gone.)
            _tray.LeftClick += () =>
            {
                _trayPopup?.HidePopup();
                ShowWindow();
            };
            _tray.RightClick += () =>
            {
                _trayPopup ??= CreateTrayPopup();
                _tray!.TryGetAnchorRect(out var anchor);
                _trayPopup.ToggleNearTray(anchor);
            };
            _tray.Show();
        }
        catch { /* tray unavailable: close-to-tray still hides, taskbar reopens */ }
    }

    private TrayPopupWindow CreateTrayPopup()
    {
        var popup = new TrayPopupWindow();
        popup.OpenMainRequested += ShowWindow;
        popup.SettingsRequested += () => { ShowWindow(); Navigate("settings"); };
        popup.NodesRequested += () => { ShowWindow(); Navigate("nodes"); };
        popup.ExitRequested += ExitApp;
        popup.PowerRequested += async () =>
        {
            await TogglePowerFromTrayAsync();
            popup.Refresh();
        };
        return popup;
    }

    private async Task TogglePowerFromTrayAsync()
    {
        if (AppState.Current.EngineState == "CONNECTED")
        {
            try
            {
                AppState.Current.ObserveEngineState(
                    await UpdateChecker
                        .DeliberateDisconnectAsync());
            }
            catch { /* status refresh shows real state */ }
        }
        else
        {
            // Tray power connects for real (was: only opened home).
            try
            {
                AppState.Current.ObserveEngineState(
                    await GrantConnect.ConnectAsync());
            }
            catch { ShowWindow(); Navigate("home"); }
            _trayPopup?.Refresh();
        }
    }

    public void Navigate(string tag)
    {
        LoginFrame.Visibility = Visibility.Collapsed;
        Nav.Visibility = Visibility.Visible;
        foreach (var item in Nav.MenuItems.OfType<NavigationViewItem>())
            if ((item.Tag as string) == tag) Nav.SelectedItem = item;
    }

    public void ShowLogin()
    {
        Nav.Visibility = Visibility.Collapsed;
        LoginFrame.Visibility = Visibility.Visible;
        var page = new LoginPage();
        page.SignedIn += () =>
        {
            RefreshFooter();
            Navigate("home");
            // Login just landed: query unread at once (the
            // query itself no-ops for subscription-link
            // sign-in, so the dot stays dark there).
            _ = (Application.Current as App)
                ?.CheckUnreadAsync(force: true);
        };
        LoginFrame.Content = page;
    }

    /// <summary>Re-create the visible page so background sync
    /// results (nodes/plan) render without a manual revisit.</summary>
    public void RefreshCurrentPage()
    {
        if (ContentFrame.CurrentSourcePageType is { } page)
            ContentFrame.Navigate(page);
    }

    public void RefreshFooter()
    {
        var s = AppState.Current;
        // Round19 (Yi): no always-on status/version card in the
        // footer; only the account block (real plan name, never
        // a fake 免费版) plus the update card when a strictly
        // newer version exists (ShowUpdateCard).
        // PlanName is account data; only the local no-plan
        // placeholder is translated.
        FooterPlan.Text = s.IsSignedIn
            ? SettingsStore.IsEnglish && s.PlanName == "暂无套餐"
                ? "No plan" : s.PlanName
            : Tr("未登录", "Not signed in");
        FooterEmail.Text = s.Email
            ?? Tr("点击登录 · 个人账户", "Click to sign in · Personal account");
        FooterAvatarText.Text = string.IsNullOrEmpty(s.Email)
            ? "F" : char.ToUpperInvariant(s.Email[0]).ToString();
        UpgradeButton.Visibility = s.IsSignedIn
            ? Visibility.Visible : Visibility.Collapsed;
        // F-mark red dot + hover text from the real unread
        // count. Unknown count (null: not queried yet, query
        // failed before any success, signed out, sublink)
        // shows no dot and names no number.
        var unread = s.IsSignedIn && s.AuthKind != "sublink"
            ? s.UnreadCount : null;
        SetUnreadCount(unread ?? 0);
        ToolTipService.SetToolTip(MessagesButton,
            unread is > 0
                ? Tr($"消息通知（{unread} 条未读）",
                    $"Notifications ({unread} unread)")
                : Tr("消息通知", "Notifications"));
    }

    private async void Upgrade_Click(object sender, RoutedEventArgs e) =>
        await Windows.System.Launcher.LaunchUriAsync(
            new Uri("https://web.flinkvpn.com/#portal=marketplace"));

    private UpdateChecker.UpdateAsset? _pendingUpdate;

    /// <summary>Round19 (Yi): the bottom-left card appears only
    /// for a strictly newer version (CheckAsync already
    /// enforces that); otherwise it stays collapsed and takes
    /// no space. Shown even when the auto dialog was dismissed
    /// with 稍后, so the reminder remains reachable.</summary>
    public void ShowUpdateCard(UpdateChecker.UpdateAsset asset)
    {
        _pendingUpdate = asset;
        RefreshUpdateCardVersion();
        UpdateCard.Visibility = Visibility.Visible;
    }

    private void RefreshUpdateCardVersion()
    {
        if (_pendingUpdate is not { } asset) return;
        UpdateCardVersion.Text = Tr(
            $"v{asset.Version} 可用（当前 v{UpdateChecker.CurrentVersion}）",
            $"v{asset.Version} available (current v{UpdateChecker.CurrentVersion})");
    }

    private async void UpdateCard_Click(object sender, RoutedEventArgs e)
    {
        if (_pendingUpdate != null)
            await OfferUpdateAsync(_pendingUpdate, manual: true);
    }

    private bool _updateDialogOpen;
    /// <summary>Concept update dialog: frosted rounded card with
    /// version + release notes, 立即更新 runs the silent chain,
    /// 稍后 silences this version for auto-checks.</summary>
    public async Task OfferUpdateAsync(UpdateChecker.UpdateAsset asset,
        bool manual)
    {
        // Suppression before any card/dialog: a version whose
        // install already failed is never auto-offered again
        // (update loop); manual offers bypass. A dismissed
        // (稍后) version keeps the card reminder, no dialog.
        if (!manual && UpdateChecker.AutoOfferSuppressed(
                asset.Version,
                SettingsStore.Current.FailedUpdateVersion))
            return;
        ShowUpdateCard(asset);
        if (_updateDialogOpen) return;
        if (!manual && SettingsStore.Current.DismissedUpdateVersion
                == asset.Version) return;
        _updateDialogOpen = true;
        try
        {
            var notes = (asset.Notes ?? "").Trim();
            if (notes.Length > 600) notes = notes[..600] + "…";
            var body = new StackPanel { Spacing = 8, MaxWidth = 420 };
            body.Children.Add(new TextBlock
            {
                Text = Tr(
                    $"新版本 v{asset.Version}（当前 v{UpdateChecker.CurrentVersion}）",
                    $"Version v{asset.Version} (current v{UpdateChecker.CurrentVersion})"),
                FontSize = 15, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                TextWrapping = TextWrapping.Wrap,
            });
            if (notes.Length > 0)
                body.Children.Add(new TextBlock
                {
                    Text = notes, FontSize = 13,
                    TextWrapping = TextWrapping.Wrap,
                    Foreground = new SolidColorBrush(
                        Color.FromArgb(255, 0x5B, 0x6B, 0x82)),
                });
            var dialog = new ContentDialog
            {
                Title = Tr("发现新版本", "Update available"),
                Content = body,
                PrimaryButtonText = Tr("立即更新", "Update now"),
                CloseButtonText = Tr("稍后", "Later"),
                DefaultButton = ContentDialogButton.Primary,
                XamlRoot = Content.XamlRoot,
            };
            dialog.Resources["ContentDialogBackground"] = new AcrylicBrush
            {
                TintColor = Color.FromArgb(255, 255, 255, 255),
                TintOpacity = 0.72, TintLuminosityOpacity = 0.9,
                FallbackColor = Color.FromArgb(255, 244, 249, 255),
            };
            dialog.Resources["ContentDialogCornerRadius"] =
                new CornerRadius(18);
            var result = await dialog.ShowAsync();
            if (result == ContentDialogResult.Primary)
                await RunUpdateAsync(asset);
            else
            {
                SettingsStore.Current.DismissedUpdateVersion =
                    asset.Version;
                SettingsStore.Save();
            }
        }
        finally { _updateDialogOpen = false; }
    }

    private async Task RunUpdateAsync(UpdateChecker.UpdateAsset asset)
    {
        try
        {
            var gen = BeginProgressToast(
                Tr("正在下载更新…", "Downloading update…"));
            void Progress(string stage, int percent) =>
                DispatcherQueue.TryEnqueue(() => UpdateProgressToast(gen,
                    percent >= 0
                        ? $"{LocalizeStage(stage)} {percent}%…"
                        : $"{LocalizeStage(stage)}…"));
            // Shared guarded flow (silent, then passive
            // fallback): the settings capsule may already be
            // running one, and two flows must never install
            // at once. AlreadyRunning is not a failure.
            var flow = await UpdateChecker
                .RunUpdateFlowAsync(asset, Progress);
            if (flow.AlreadyRunning)
            {
                ShowToast(InfoBarSeverity.Informational, Tr(
                    "更新已在进行中，请稍候。",
                    "An update is already in progress."));
                return;
            }
            if (flow.Handled)
            {
                ShowToast(InfoBarSeverity.Success, Tr(
                    $"新版本 {asset.Version} 正在静默安装，完成后自动重启。",
                    $"Version {asset.Version} is installing silently "
                    + "and will restart when done."));
                return;
            }
            ShowToast(InfoBarSeverity.Success, Tr(
                $"新版本 {asset.Version} 安装程序已启动，完成后应用将自动重启。",
                $"The version {asset.Version} installer has started; "
                + "the app will restart when it finishes."));
            // No ExitApp here: MSI kill-gui closes us when
            // files move and the detached relauncher brings
            // the GUI back on success/failure/cancel alike;
            // exiting now stranded a cancelled install.
        }
        catch (Exception ex)
        {
            // In-session failure: suppress auto re-offer of
            // this version (manual retry stays on the card /
            // settings capsule).
            SettingsStore.Current.FailedUpdateVersion =
                asset.Version;
            SettingsStore.Save();
            ShowToast(InfoBarSeverity.Error, ex.Message);
        }
    }

    private void Nav_SelectionChanged(NavigationView sender,
        NavigationViewSelectionChangedEventArgs args)
    {
        if (args.SelectedItem is not NavigationViewItem item) return;
        var page = item.Tag as string switch
        {
            "nodes" => typeof(NodesPage),
            "account" => typeof(AccountPage),
            "settings" => typeof(SettingsPage),
            _ => typeof(HomePage),
        };
        if (ContentFrame.CurrentSourcePageType != page)
            ContentFrame.Navigate(page);
    }

    private void AccountFooter_Click(object sender, RoutedEventArgs e)
    {
        if (AppState.Current.IsSignedIn) Navigate("account");
        else ShowLogin();
    }

    /// <summary>Unread message count for the F-mark red dot,
    /// fed by RefreshFooter from AppState.UnreadCount (real
    /// backend count via AccountSync.RefreshUnreadCountAsync;
    /// unknown counts arrive here as 0, dot hidden).</summary>
    public void SetUnreadCount(int count) =>
        UnreadDot.Visibility = count > 0
            ? Visibility.Visible : Visibility.Collapsed;

    private async void Social_Click(object sender, RoutedEventArgs e)
    {
        var url = (sender as Button)?.Tag as string switch
        {
            "telegram" => "https://t.me/flyline_vpn_bot",
            "github" => "https://github.com/gccltd/flylink-desktop",
            // Yi round14: F mark = message notifications;
            // deep-links to the portal notifications page
            // (same target as Mac/Android).
            "messages" =>
                "https://web.flinkvpn.com/#portal=notifications",
            _ => "https://flinkvpn.com",
        };
        await Windows.System.Launcher.LaunchUriAsync(new Uri(url));
    }

    public void ShowWindow()
    {
        AppWindow.Show();
        Activate();
        RefreshFooter();
    }

    public void ExitApp()
    {
        _exiting = true;
        _trayPopup?.HidePopup();
        _tray?.Dispose();
        Application.Current.Exit();
    }
}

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


    private void ApplyCaptionColors()
    {
        var dark = RootGrid.ActualTheme == ElementTheme.Dark;
        var bar = AppWindow.TitleBar;
        bar.ButtonBackgroundColor = Microsoft.UI.Colors.Transparent;
        bar.ButtonInactiveBackgroundColor = Microsoft.UI.Colors.Transparent;
        bar.ButtonForegroundColor = dark ? Color.FromArgb(255, 237, 243, 251) : Color.FromArgb(255, 32, 41, 56);
        bar.ButtonInactiveForegroundColor = dark ? Color.FromArgb(255, 159, 176, 195) : Color.FromArgb(255, 137, 147, 163);
        bar.ButtonHoverBackgroundColor = dark ? Color.FromArgb(255, 29, 51, 82) : Color.FromArgb(255, 227, 238, 255);
        bar.ButtonHoverForegroundColor = bar.ButtonForegroundColor;
        bar.ButtonPressedBackgroundColor = dark ? Color.FromArgb(255, 36, 66, 106) : Color.FromArgb(255, 207, 228, 255);
        bar.ButtonPressedForegroundColor = bar.ButtonForegroundColor;
    }

    private void ApplyLanguage()
    {
        NavHome.Content = SettingsStore.Tr("连接首页", "Home");
        NavNodes.Content = SettingsStore.Tr("节点选择", "Nodes");
        NavAccount.Content = SettingsStore.Tr("账户中心", "Account");
        NavSettings.Content = SettingsStore.Tr("系统设置", "Settings");
    }
    public MainWindow()
    {
        Instance = this;
        InitializeComponent();
        _toastTimer.Tick += (_, _) =>
        {
            _toastTimer.Stop();
            ToastCapsule.Visibility = Visibility.Collapsed;
        };
        // No Mica/Acrylic backdrop: composition surfaces cost
        // working set; the sky gradient + wave strip carry the look.
        ExtendsContentIntoTitleBar = true;
        WindowChrome.ApplyIcon(this);
        // Logical 1120x744 scaled by DPI: a raw physical resize
        // squeezed the window to half size at 200% (Yi 2026-12-24).
        WindowChrome.ResizeLogicalCentered(this, 1120, 744);
        AppWindow.TitleBar.PreferredHeightOption = TitleBarHeightOption.Tall;
        // Round16 (Yi, v0.2.0 real machine): system caption
        // hover was a dark grey block clipped by the rounded
        // window corner, glyphs near-invisible on the light
        // shell. Theme the caption buttons: transparent rest,
        // light-blue hover/pressed, dark glyphs (dark twin).
        ApplyCaptionColors();
        RootGrid.ActualThemeChanged += (_, _) => ApplyCaptionColors();
        AppWindow.Closing += (_, e) =>
        {
            if (_exiting) return;
            e.Cancel = true;
            if (SettingsStore.Current.CloseBehavior == "exit") ExitApp();
            else
            {
                AppWindow.Hide();
                // Tray-resident: return resident pages to the OS;
                // they fault back in on show. Private memory is
                // already ~46MB; this trims the shared-page set.
                GC.Collect();
                EmptyWorkingSet(GetCurrentProcess());
            }
        };

        var capture = Environment.GetEnvironmentVariable("FLINK_CAPTURE");
        var capturePage = Environment.GetEnvironmentVariable("FLINK_CAPTURE_PAGE") ?? "home";
        if (!string.IsNullOrEmpty(capture))
        {
            AppState.ApplyCaptureFixture();
            SetUnreadCount(1); // fixture only: verify red dot renders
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
                ShowToastCore(InfoBarSeverity.Success, "同步完成。");
            else
                ShowToastCore(InfoBarSeverity.Informational,
                    "延迟测试中 12/16…", progress: true);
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
            await bitmap.RenderAsync(element);
            var pixels = await bitmap.GetPixelsAsync();
            using var stream = File.Create(path);
            var encoder = await Windows.Graphics.Imaging.BitmapEncoder.CreateAsync(
                Windows.Graphics.Imaging.BitmapEncoder.PngEncoderId,
                stream.AsRandomAccessStream());
            encoder.SetPixelData(
                Windows.Graphics.Imaging.BitmapPixelFormat.Bgra8,
                Windows.Graphics.Imaging.BitmapAlphaMode.Premultiplied,
                (uint)bitmap.PixelWidth, (uint)bitmap.PixelHeight, 96, 96,
                System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions.ToArray(pixels));
            await encoder.FlushAsync();
        }
        finally { _exiting = true; Application.Current.Exit(); }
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
                if (!Ipc.IsConnected) await Ipc.ConnectAsync();
                AppState.Current.ObserveEngineState(
                    await Ipc.StopEngineAsync());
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
        page.SignedIn += () => { RefreshFooter(); Navigate("home"); };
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
        FooterEmail.Text = s.Email ?? "未登录";
        FooterSub.Text = s.Email == null ? "点击登录 · 个人账户" : "个人账户";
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

    /// <summary>Unread message count for the F-mark red dot.
    /// No backend notification source exists yet (portal has
    /// no unread API), so this stays 0 and the dot hidden
    /// until a real count is wired in - never faked.</summary>
    public void SetUnreadCount(int count) =>
        UnreadDot.Visibility = count > 0
            ? Visibility.Visible : Visibility.Collapsed;

    private async void Social_Click(object sender, RoutedEventArgs e)
    {
        var url = (sender as Button)?.Tag as string switch
        {
            "telegram" => "https://t.me/flyline_vpn_bot",
            "github" => "https://github.com/gccltd/flylink-desktop",
            // Yi round14: F mark = message notifications. The
            // web portal has no message-list page yet
            // (/messages, /web/messages, /notifications all
            // 404, checked 2026-12-23), so land on the portal
            // itself instead of a dead link.
            "messages" => "https://portal.flinkvpn.com",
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

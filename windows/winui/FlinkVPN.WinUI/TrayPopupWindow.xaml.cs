using System.Runtime.InteropServices;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Input;
using Windows.Graphics;
using Windows.System;
using WinRT.Interop;

namespace FlinkVPN.WinUI;

public sealed partial class TrayPopupWindow : Window
{
    public event Action? OpenMainRequested;
    public event Action? SettingsRequested;
    public event Action? NodesRequested;
    public event Action? PowerRequested;
    public event Action? ExitRequested;

    private const double LogicalWidth = 360;
    // Round12 (Yi): height fits content, no big blank block at
    // the bottom. Measured per show (duration line appears when
    // connected); 560 was the old fixed height.
    private double LogicalHeight = 470;
    private const double MarginDip = 12;

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X; public int Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct MSLLHOOKSTRUCT
    {
        public POINT pt;
        public uint mouseData;
        public uint flags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    private delegate IntPtr LowLevelMouseProc(int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern IntPtr SetWindowsHookEx(int idHook,
        LowLevelMouseProc lpfn, IntPtr hMod, uint dwThreadId);
    [DllImport("user32.dll")]
    private static extern bool UnhookWindowsHookEx(IntPtr hhk);
    [DllImport("user32.dll")]
    private static extern IntPtr CallNextHookEx(IntPtr hhk, int nCode,
        IntPtr wParam, IntPtr lParam);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr GetModuleHandle(string? lpModuleName);
    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);
    [DllImport("user32.dll")]
    private static extern bool BringWindowToTop(IntPtr hWnd);
    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hWnd, IntPtr processId);
    [DllImport("kernel32.dll")]
    private static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")]
    private static extern bool AttachThreadInput(uint idAttach,
        uint idAttachTo, bool fAttach);
    [DllImport("user32.dll")]
    private static extern IntPtr MonitorFromPoint(POINT pt, uint dwFlags);
    [DllImport("shcore.dll")]
    private static extern int GetDpiForMonitor(IntPtr hMonitor, int dpiType,
        out uint dpiX, out uint dpiY);

    private DateTimeOffset _hiddenAt = DateTimeOffset.MinValue;
    private LowLevelMouseProc? _mouseProc;
    private IntPtr _mouseHook;

    public TrayPopupWindow()
    {
        InitializeComponent();
        ExtendsContentIntoTitleBar = true;
        WindowChrome.ApplyIcon(this);
        // Logical size scaled by DPI (physical 360x560 was half
        // size at 200% and read as "no tray UI", Yi 2026-12-24).
        WindowChrome.ResizeLogical(this, LogicalWidth, LogicalHeight);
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
        // One popup instance lives for the app's lifetime (hide,
        // never close); unsubscribe if it ever truly closes.
        SettingsStore.LanguageChanged += ApplyLanguage;
        Closed += (_, _) =>
            SettingsStore.LanguageChanged -= ApplyLanguage;
        ApplyLanguage();
        FitHeightToContent();
        WindowChrome.ResizeLogical(this, LogicalWidth, LogicalHeight);
        Activated += (_, e) =>
        {
            if (e.WindowActivationState == WindowActivationState.Deactivated)
                HidePopup();
        };
    }

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    /// <summary>Re-apply every popup string in the current UI
    /// language; Refresh() re-renders the dynamic status/node
    /// lines from current state.</summary>
    private void ApplyLanguage()
    {
        TrafficLabel.Text = Tr("剩余流量", "Remaining data");
        OpenMainText.Text = Tr("打开主窗口", "Open main window");
        ExitText.Text = Tr("退出", "Exit");
        Refresh();
    }

    public void Refresh()
    {
        var s = AppState.Current;
        var connected = s.EngineState == "CONNECTED";
        StatusText.Text = connected ? Tr("已连接", "Connected")
            : s.EngineState == "BUSY" ? Tr("连接中…", "Connecting…")
            : Tr("未连接", "Not connected");
        PowerButton.Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(
            connected ? Windows.UI.Color.FromArgb(255, 0x12, 0xB9, 0x81)
                      : Windows.UI.Color.FromArgb(255, 0x15, 0x5C, 0xFF));
        // SelectedNodeName is node data; only the local
        // auto-recommend placeholder is translated.
        NodeName.Text = string.IsNullOrEmpty(s.SelectedNodeName)
                || s.SelectedNodeName == "自动推荐"
            ? Tr("自动推荐", "Auto (recommended)")
            : $"{(string.IsNullOrEmpty(s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId)?.Region) ? "" : s.Nodes.First(n => n.Id == s.SelectedNodeId).Region + " · ")}{s.SelectedNodeName}";
        NodeSub.Text = connected
            ? Tr("已连接节点", "Connected node")
            : Tr("已选择节点", "Selected node");
        var node = s.Nodes.FirstOrDefault(n => n.Id == s.SelectedNodeId);
        NodeFlag.Code = node?.Flag ?? node?.Region;
        StatusShield.Visibility = connected
            ? Visibility.Visible : Visibility.Collapsed;
        StatusText.Foreground = new Microsoft.UI.Xaml.Media.SolidColorBrush(
            connected ? Windows.UI.Color.FromArgb(255, 0x0E, 0x9F, 0x6E)
                      : SettingsStore.IsDark ? Windows.UI.Color.FromArgb(255, 0xED, 0xF3, 0xFB) : Windows.UI.Color.FromArgb(255, 0x20, 0x29, 0x38));
        DurationText.Text = connected
            ? AppState.Current.ConnectedDurationText : "";
        TrafficText.Text = s.TotalGb > 0 ? $"{s.RemainingGb:0.00} GB / {s.TotalGb:0.00} GB" : "—";
        TrafficBar.Value = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
    }

    private void FitHeightToContent()
    {
        ContentPanel.Measure(new Windows.Foundation.Size(
            LogicalWidth - 48, double.PositiveInfinity));
        // +36 padding, +4 slack so rounding/border never leaves
        // the content a hair taller than the window (which made
        // the ScrollViewer think it had something to scroll).
        var desired = ContentPanel.DesiredSize.Height + 40;
        if (desired > 200) LogicalHeight = Math.Ceiling(desired);
    }

    public void HidePopup()
    {
        UnhookOutsideClick();
        if (!AppWindow.IsVisible) return;
        AppWindow.Hide();
        _hiddenAt = DateTimeOffset.Now;
    }

    /// <summary>Right-click toggle. <paramref name="anchor"/> is the
    /// tray icon's screen rect (physical px); the popup is placed
    /// directly above it (below/beside it when the taskbar is on
    /// another edge), fully inside that display's work area, so it
    /// never covers the taskbar/tray itself (Yi round 10).</summary>
    public void ToggleNearTray(RectInt32 anchor)
    {
        if (AppWindow.IsVisible) { HidePopup(); return; }
        // Clicking the tray icon deactivates (auto-hides) the popup
        // first; without this guard the same click reopens it and
        // the toggle looks broken.
        if (DateTimeOffset.Now - _hiddenAt < TimeSpan.FromMilliseconds(300)) return;
        Refresh();
        FitHeightToContent();

        var center = new PointInt32(
            anchor.X + anchor.Width / 2, anchor.Y + anchor.Height / 2);
        var display = DisplayArea.GetFromPoint(center, DisplayAreaFallback.Primary);
        var work = display.WorkArea;
        var outer = display.OuterBounds;
        var scale = ScaleForPoint(center);
        var margin = (int)Math.Round(MarginDip * scale);
        // Clamp to the work area: at 200% on a short display the
        // unclamped content height exceeds the work area, and the
        // OS then shoves the window down over the taskbar to keep
        // its top on screen. Content scrolls when clamped.
        var w = Math.Min((int)Math.Round(LogicalWidth * scale),
            Math.Max(0, work.Width - 2 * margin));
        var h = Math.Min((int)Math.Round(LogicalHeight * scale),
            Math.Max(0, work.Height - 2 * margin));

        // Which edge is the taskbar on? Work area inset vs outer
        // bounds tells us; place the popup on the inward side of
        // the icon, right/top-aligned to it, then clamp inside
        // the work area on both axes.
        int x, y;
        if (work.Y > outer.Y)
        {
            // Taskbar on top: popup below the icon.
            x = anchor.X + anchor.Width - w;
            y = anchor.Y + anchor.Height + margin;
        }
        else if (work.X > outer.X)
        {
            // Taskbar on the left: popup right of the icon.
            x = anchor.X + anchor.Width + margin;
            y = anchor.Y + anchor.Height - h;
        }
        else if (work.X + work.Width < outer.X + outer.Width)
        {
            // Taskbar on the right: popup left of the icon.
            x = anchor.X - margin - w;
            y = anchor.Y + anchor.Height - h;
        }
        else
        {
            // Taskbar at the bottom (or auto-hidden, work == outer):
            // popup above the icon, so its bottom edge stays above
            // the icon/taskbar instead of covering the tray.
            x = anchor.X + anchor.Width - w;
            y = anchor.Y - margin - h;
        }
        x = Math.Clamp(x, work.X + margin, work.X + work.Width - w - margin);
        y = Math.Clamp(y, work.Y + margin, work.Y + work.Height - h - margin);
        var rect = new RectInt32(x, y, w, h);

        AppWindow.MoveAndResize(rect);
        AppWindow.Show();
        // Re-assert after Show: showing can make the OS re-clamp
        // the rect (DPI change across monitors, work-area fit).
        AppWindow.MoveAndResize(rect);
        ForceForeground();
        Activate();
        // Focus the root (not the power button) so Esc reaches
        // Root_PreviewKeyDown without Space/Enter toggling power.
        RootGrid.Focus(FocusState.Programmatic);
        HookOutsideClick();
    }

    /// <summary>DPI scale of the display the tray icon is on, which
    /// may differ from the display this hidden window last sat on.</summary>
    private double ScaleForPoint(PointInt32 point)
    {
        try
        {
            var monitor = MonitorFromPoint(
                new POINT { X = point.X, Y = point.Y },
                2 /*MONITOR_DEFAULTTONEAREST*/);
            if (monitor != IntPtr.Zero
                && GetDpiForMonitor(monitor, 0 /*MDT_EFFECTIVE_DPI*/,
                    out var dpiX, out _) == 0 && dpiX > 0)
                return dpiX / 96.0;
        }
        catch { /* fall through to the window's own DPI */ }
        return WindowChrome.Scale(this);
    }

    /// <summary>Actually take the foreground. Activate() alone can
    /// leave the popup unfocused after a tray click (foreground
    /// restrictions), which is why clicking the desktop never
    /// deactivated/hid it (Yi round 10). Attaching to the current
    /// foreground thread lifts the restriction for this call.</summary>
    private void ForceForeground()
    {
        try
        {
            var hwnd = WindowNative.GetWindowHandle(this);
            var foreground = GetForegroundWindow();
            if (foreground == hwnd) return;
            var foregroundThread = foreground == IntPtr.Zero
                ? 0 : GetWindowThreadProcessId(foreground, IntPtr.Zero);
            var currentThread = GetCurrentThreadId();
            var attached = foregroundThread != 0
                && foregroundThread != currentThread
                && AttachThreadInput(currentThread, foregroundThread, true);
            try
            {
                BringWindowToTop(hwnd);
                SetForegroundWindow(hwnd);
            }
            finally
            {
                if (attached)
                    AttachThreadInput(currentThread, foregroundThread, false);
            }
        }
        catch { /* outside-click hook still dismisses the popup */ }
    }

    /// <summary>Belt and braces for "click desktop to dismiss": a
    /// low-level mouse hook, installed only while the popup is
    /// visible, hides it on any button press outside its rect --
    /// even if it never became the foreground window and so never
    /// receives a Deactivated event. The click itself is not
    /// swallowed; the desktop/other window still gets it. A press
    /// on the tray icon hides here first, and the following
    /// right-click toggle is absorbed by the 300 ms guard above.</summary>
    private void HookOutsideClick()
    {
        if (_mouseHook != IntPtr.Zero) return;
        _mouseProc = (nCode, wParam, lParam) =>
        {
            const int WM_LBUTTONDOWN = 0x0201;
            const int WM_RBUTTONDOWN = 0x0204;
            const int WM_MBUTTONDOWN = 0x0207;
            var msg = (int)wParam.ToInt64();
            if (nCode >= 0 && (msg == WM_LBUTTONDOWN
                    || msg == WM_RBUTTONDOWN || msg == WM_MBUTTONDOWN))
            {
                var data = Marshal.PtrToStructure<MSLLHOOKSTRUCT>(lParam);
                var pos = AppWindow.Position;
                var size = AppWindow.Size;
                var inside = data.pt.X >= pos.X && data.pt.X < pos.X + size.Width
                    && data.pt.Y >= pos.Y && data.pt.Y < pos.Y + size.Height;
                if (!inside)
                    DispatcherQueue.TryEnqueue(HidePopup);
            }
            return CallNextHookEx(_mouseHook, nCode, wParam, lParam);
        };
        _mouseHook = SetWindowsHookEx(14 /*WH_MOUSE_LL*/, _mouseProc,
            GetModuleHandle(null), 0);
    }

    private void UnhookOutsideClick()
    {
        if (_mouseHook == IntPtr.Zero) return;
        UnhookWindowsHookEx(_mouseHook);
        _mouseHook = IntPtr.Zero;
        _mouseProc = null;
    }

    private void Root_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape)
        {
            e.Handled = true;
            HidePopup();
        }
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

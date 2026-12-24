using System.Runtime.InteropServices;
using Windows.Graphics;

namespace FlinkVPN.WinUI.Services;

/// <summary>Native Shell_NotifyIcon tray icon (no third-party package;
/// H.NotifyIcon crashed XamlCompiler in CI). Left click opens the main
/// window, right click toggles the tray mini popup (Yi round 10).</summary>
public sealed class TrayIcon : IDisposable
{
    private const uint NIM_ADD = 0x00000000;
    private const uint NIM_DELETE = 0x00000002;
    private const uint NIM_SETVERSION = 0x00000004;
    private const uint NIF_MESSAGE = 0x00000001;
    private const uint NIF_ICON = 0x00000002;
    private const uint NIF_TIP = 0x00000004;
    private const uint WM_USER = 0x0400;
    public const uint CallbackMessage = WM_USER + 0x51;
    private const uint WM_LBUTTONUP = 0x0202;
    private const uint WM_RBUTTONUP = 0x0205;
    private const uint WM_CONTEXTMENU = 0x007B;
    // NOTIFYICON_VERSION_4 reports left click as NIN_SELECT /
    // NIN_KEYSELECT and right click as WM_CONTEXTMENU instead of (or
    // in addition to) the raw button-up messages, depending on how
    // the icon was invoked. Handle both spellings; HandleMessage
    // de-duplicates a pair arriving for the same click.
    private const uint NIN_SELECT = WM_USER + 0;
    private const uint NIN_KEYSELECT = WM_USER + 1;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct NOTIFYICONDATA
    {
        public uint cbSize;
        public IntPtr hWnd;
        public uint uID;
        public uint uFlags;
        public uint uCallbackMessage;
        public IntPtr hIcon;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
        public string szTip;
        public uint dwState;
        public uint dwStateMask;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)]
        public string szInfo;
        public uint uTimeoutOrVersion;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)]
        public string szInfoTitle;
        public uint dwInfoFlags;
        public Guid guidItem;
        public IntPtr hBalloonIcon;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NOTIFYICONIDENTIFIER
    {
        public uint cbSize;
        public IntPtr hWnd;
        public uint uID;
        public Guid guidItem;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X; public int Y; }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern bool Shell_NotifyIcon(uint dwMessage, ref NOTIFYICONDATA lpData);

    [DllImport("shell32.dll")]
    private static extern int Shell_NotifyIconGetRect(
        ref NOTIFYICONIDENTIFIER identifier, out RECT iconRect);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr LoadImage(IntPtr hInst, string name, uint type,
        int cx, int cy, uint fuLoad);

    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out POINT point);
    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int index);

    private NOTIFYICONDATA _data;
    private readonly IntPtr _hwnd;
    private bool _added;
    private DateTimeOffset _lastLeftAt = DateTimeOffset.MinValue;
    private DateTimeOffset _lastRightAt = DateTimeOffset.MinValue;
    public event Action? LeftClick;
    public event Action? RightClick;

    public TrayIcon(IntPtr hwnd, string iconPath)
    {
        _hwnd = hwnd;
        // System small-icon metric (DPI-aware) instead of fixed 32.
        var size = GetSystemMetrics(49 /*SM_CXSMICON*/);
        if (size <= 0) size = 32;
        var hIcon = LoadImage(IntPtr.Zero, iconPath, 1 /*IMAGE_ICON*/, size, size,
            0x00000010 /*LR_LOADFROMFILE*/);
        _data = new NOTIFYICONDATA
        {
            cbSize = (uint)Marshal.SizeOf<NOTIFYICONDATA>(),
            hWnd = hwnd,
            uID = 1,
            uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP,
            uCallbackMessage = CallbackMessage,
            hIcon = hIcon,
            szTip = "FlinkVPN",
            szInfo = "",
            szInfoTitle = "",
        };
    }

    public void Show()
    {
        if (_added) return;
        _added = Shell_NotifyIcon(NIM_ADD, ref _data);
        if (_added)
        {
            _data.uTimeoutOrVersion = 4; // NOTIFYICON_VERSION_4
            Shell_NotifyIcon(NIM_SETVERSION, ref _data);
        }
    }

    /// <summary>Screen rect (physical px) of the tray icon itself, so
    /// the mini popup can sit directly above it instead of guessing
    /// the bottom-right corner of whichever display the hidden popup
    /// window last sat on. Falls back to a 1x1 rect at the cursor
    /// (icon in the overflow flyout, or the shell call fails); the
    /// cursor is on the icon/flyout when the click arrives.</summary>
    public bool TryGetAnchorRect(out RectInt32 anchor)
    {
        var id = new NOTIFYICONIDENTIFIER
        {
            cbSize = (uint)Marshal.SizeOf<NOTIFYICONIDENTIFIER>(),
            hWnd = _hwnd,
            uID = 1,
            guidItem = Guid.Empty,
        };
        if (Shell_NotifyIconGetRect(ref id, out var rect) == 0 /*S_OK*/
            && rect.Right > rect.Left && rect.Bottom > rect.Top)
        {
            anchor = new RectInt32(rect.Left, rect.Top,
                rect.Right - rect.Left, rect.Bottom - rect.Top);
            return true;
        }
        if (GetCursorPos(out var point))
        {
            anchor = new RectInt32(point.X, point.Y, 1, 1);
            return true;
        }
        anchor = new RectInt32(0, 0, 0, 0);
        return false;
    }

    private static bool IsDuplicate(ref DateTimeOffset last)
    {
        var now = DateTimeOffset.Now;
        if (now - last < TimeSpan.FromMilliseconds(300)) return true;
        last = now;
        return false;
    }

    /// <returns>true when the message was the tray callback.</returns>
    public bool HandleMessage(uint msg, IntPtr wParam, IntPtr lParam)
    {
        if (msg != CallbackMessage) return false;
        var evt = (uint)(lParam.ToInt64() & 0xFFFF);
        if (evt == WM_LBUTTONUP || evt == NIN_SELECT || evt == NIN_KEYSELECT)
        {
            // Left click: open the main window. De-duplicated so a
            // WM_LBUTTONUP + NIN_SELECT pair fires only once.
            if (!IsDuplicate(ref _lastLeftAt)) LeftClick?.Invoke();
        }
        else if (evt == WM_RBUTTONUP || evt == WM_CONTEXTMENU)
        {
            // Right click: toggle the mini popup. De-duplicated so
            // a WM_RBUTTONUP + WM_CONTEXTMENU pair does not open
            // and immediately re-close it.
            if (!IsDuplicate(ref _lastRightAt)) RightClick?.Invoke();
        }
        return true;
    }

    public void Dispose()
    {
        if (_added) Shell_NotifyIcon(NIM_DELETE, ref _data);
        _added = false;
    }
}

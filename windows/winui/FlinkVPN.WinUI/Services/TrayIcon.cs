using System.Runtime.InteropServices;

namespace FlinkVPN.WinUI.Services;

/// <summary>Native Shell_NotifyIcon tray icon (no third-party package;
/// H.NotifyIcon crashed XamlCompiler in CI). Left click toggles the
/// tray popup, right click opens the context menu callback.</summary>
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

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern bool Shell_NotifyIcon(uint dwMessage, ref NOTIFYICONDATA lpData);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr LoadImage(IntPtr hInst, string name, uint type,
        int cx, int cy, uint fuLoad);

    private NOTIFYICONDATA _data;
    private bool _added;
    public event Action? LeftClick;
    public event Action? RightClick;

    public TrayIcon(IntPtr hwnd, string iconPath)
    {
        var hIcon = LoadImage(IntPtr.Zero, iconPath, 1 /*IMAGE_ICON*/, 32, 32,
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

    /// <returns>true when the message was the tray callback.</returns>
    public bool HandleMessage(uint msg, IntPtr wParam, IntPtr lParam)
    {
        if (msg != CallbackMessage) return false;
        var evt = (uint)(lParam.ToInt64() & 0xFFFF);
        if (evt == WM_LBUTTONUP) LeftClick?.Invoke();
        else if (evt == WM_RBUTTONUP) RightClick?.Invoke();
        return true;
    }

    public void Dispose()
    {
        if (_added) Shell_NotifyIcon(NIM_DELETE, ref _data);
        _added = false;
    }
}

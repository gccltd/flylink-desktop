using System.Runtime.InteropServices;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Windows.Graphics;
using WinRT.Interop;

namespace FlinkVPN.WinUI.Services;

/// <summary>
/// AppWindow sizes/positions are PHYSICAL pixels, XAML layout is
/// logical (DIP). Resizing to a raw 1120x744 on a 200% display
/// produced a 560x372 DIP window: squeezed and clipped (Yi
/// real-machine 2026-12-24). All window geometry goes through
/// here so logical sizes scale by the window's actual DPI.
/// </summary>
public static class WindowChrome
{
    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hWnd);

    public static double Scale(Window window)
    {
        var dpi = GetDpiForWindow(WindowNative.GetWindowHandle(window));
        return dpi == 0 ? 1.0 : dpi / 96.0;
    }

    public static void ResizeLogical(Window window, double widthDip, double heightDip)
    {
        var scale = Scale(window);
        window.AppWindow.Resize(new SizeInt32(
            (int)Math.Round(widthDip * scale),
            (int)Math.Round(heightDip * scale)));
    }

    /// <summary>Resize to a logical size, clamped to the work area,
    /// and center in it.</summary>
    public static void ResizeLogicalCentered(Window window, double widthDip, double heightDip)
    {
        var scale = Scale(window);
        var area = DisplayArea.GetFromWindowId(
            window.AppWindow.Id, DisplayAreaFallback.Primary).WorkArea;
        var w = Math.Min((int)Math.Round(widthDip * scale), area.Width);
        var h = Math.Min((int)Math.Round(heightDip * scale), area.Height);
        window.AppWindow.MoveAndResize(new RectInt32(
            area.X + (area.Width - w) / 2,
            area.Y + (area.Height - h) / 2, w, h));
    }

    /// <summary>Taskbar / Alt-Tab / title-bar icon. Without this the
    /// unpackaged app shows the default blank icon (Yi 2026-12-24:
    /// taskbar icon missing).</summary>
    public static void ApplyIcon(Window window)
    {
        try
        {
            var icon = Path.Combine(AppContext.BaseDirectory, "Assets", "flinkvpn.ico");
            if (File.Exists(icon)) window.AppWindow.SetIcon(icon);
        }
        catch { /* icon is cosmetic; never block startup */ }
    }
}

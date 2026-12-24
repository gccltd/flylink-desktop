using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>
/// Lucide line icon, same vendored path data as the Compose
/// FlinkIcons.kt (24x24 viewBox, 2-unit round stroke; ISC/MIT,
/// notices in THIRD-PARTY-NOTICES.md). Replaces the Segoe
/// FontIcon glyphs so account/settings/nodes icons carry the
/// same line style as Compose instead of filled system glyphs.
/// Usage: &lt;controls:LucideIcon Icon="Gauge" Width="20" Height="20"
/// Stroke="{StaticResource TextSecondaryBrush}" /&gt;
/// </summary>
public sealed class LucideIcon : Grid
{
    public LucideIcon() => ActualThemeChanged += (_, _) => Redraw();

    public static readonly DependencyProperty IconProperty =
        DependencyProperty.Register(nameof(Icon), typeof(string),
            typeof(LucideIcon), new PropertyMetadata(null,
                (d, _) => ((LucideIcon)d).Redraw()));

    public static readonly DependencyProperty StrokeProperty =
        DependencyProperty.Register(nameof(Stroke), typeof(Brush),
            typeof(LucideIcon), new PropertyMetadata(null,
                (d, _) => ((LucideIcon)d).Redraw()));

    public static readonly DependencyProperty StrokeWidthProperty =
        DependencyProperty.Register(nameof(StrokeWidth), typeof(double),
            typeof(LucideIcon), new PropertyMetadata(2.0,
                (d, _) => ((LucideIcon)d).Redraw()));

    public string? Icon
    {
        get => (string?)GetValue(IconProperty);
        set => SetValue(IconProperty, value);
    }

    public Brush? Stroke
    {
        get => (Brush?)GetValue(StrokeProperty);
        set => SetValue(StrokeProperty, value);
    }

    public double StrokeWidth
    {
        get => (double)GetValue(StrokeWidthProperty);
        set => SetValue(StrokeWidthProperty, value);
    }

    // Path data verbatim from FlinkIcons.kt (Compose source).
    private static readonly Dictionary<string, (string[] Paths, string[] Filled)> Icons = new()
    {
        ["House"] = (new[] {
            "M15 21v-8a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v8",
            "M3 10a2 2 0 0 1 .709-1.528l7-6a2 2 0 0 1 2.582 0l7 6A2 2 0 0 1 21 10v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" },
            Array.Empty<string>()),
        ["Globe"] = (new[] {
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
            "M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20",
            "M2 12h20" }, Array.Empty<string>()),
        ["CircleUserRound"] = (new[] {
            "M17.925 20.056a6 6 0 0 0-11.851.001",
            "M8 11a4 4 0 1 0 8 0a4 4 0 1 0-8 0",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0" }, Array.Empty<string>()),
        ["Settings"] = (new[] {
            "M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915",
            "M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0" }, Array.Empty<string>()),
        ["Mail"] = (new[] {
            "m22 7-8.991 5.727a2 2 0 0 1-2.009 0L2 7",
            "M4 4h16a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z" },
            Array.Empty<string>()),
        ["Lock"] = (new[] {
            "M5 11h14a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2z",
            "M7 11V7a5 5 0 0 1 10 0v4" }, Array.Empty<string>()),
        ["Power"] = (new[] {
            "M12 2v10", "M18.4 6.6a9 9 0 1 1-12.77.04" }, Array.Empty<string>()),
        ["Rocket"] = (new[] {
            "M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5",
            "M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09",
            "M9 12a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.4 22.4 0 0 1-4 2z",
            "M9 12H4s.55-3.03 2-4c1.62-1.08 5 .05 5 .05" }, Array.Empty<string>()),
        ["PanelBottom"] = (new[] {
            "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
            "M3 15h18" }, Array.Empty<string>()),
        ["Shield"] = (new[] {
            "M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z" },
            Array.Empty<string>()),
        ["Palette"] = (new[] {
            "M12 22a1 1 0 0 1 0-20 10 9 0 0 1 10 9 5 5 0 0 1-5 5h-2.25a1.75 1.75 0 0 0-1.4 2.8l.3.4a1.75 1.75 0 0 1-1.4 2.8z" },
            new[] {
            "M13 6.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
            "M17 10.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
            "M6 12.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
            "M8 7.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0" }),
        ["Type"] = (new[] { "M4 7V4h16v3", "M9 20h6", "M12 4v16" },
            Array.Empty<string>()),
        ["Languages"] = (new[] {
            "m5 8 6 6", "m4 14 6-6 2-3", "M2 5h12", "M7 2h1",
            "m22 22-5-10-5 10", "M14 18h6" }, Array.Empty<string>()),
        ["Package"] = (new[] {
            "M11 21.73a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16V8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73z",
            "M12 22V12", "M3.29 7 12 12l8.71-5", "m7.5 4.27 9 5.15" },
            Array.Empty<string>()),
        ["Gift"] = (new[] {
            "M12 7v14",
            "M20 11v8a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-8",
            "M7.5 7a1 1 0 0 1 0-5A4.8 8 0 0 1 12 7a4.8 8 0 0 1 4.5-5 1 1 0 0 1 0 5",
            "M4 7h16a1 1 0 0 1 1 1v2a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z" },
            Array.Empty<string>()),
        ["Wallet"] = (new[] {
            "M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 1 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1",
            "M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4" }, Array.Empty<string>()),
        ["UserPlus"] = (new[] {
            "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2",
            "M5 7a4 4 0 1 0 8 0a4 4 0 1 0-8 0",
            "M19 8v6", "M22 11h-6" }, Array.Empty<string>()),
        ["ReceiptText"] = (new[] {
            "M13 16H8", "M14 8H8", "M16 12H8",
            "M4 3a1 1 0 0 1 1-1 1.3 1.3 0 0 1 .7.2l.933.6a1.3 1.3 0 0 0 1.4 0l.934-.6a1.3 1.3 0 0 1 1.4 0l.933.6a1.3 1.3 0 0 0 1.4 0l.933-.6a1.3 1.3 0 0 1 1.4 0l.934.6a1.3 1.3 0 0 0 1.4 0l.933-.6A1.3 1.3 0 0 1 19 2a1 1 0 0 1 1 1v18a1 1 0 0 1-1 1 1.3 1.3 0 0 1-.7-.2l-.933-.6a1.3 1.3 0 0 0-1.4 0l-.934.6a1.3 1.3 0 0 1-1.4 0l-.933-.6a1.3 1.3 0 0 0-1.4 0l-.933.6a1.3 1.3 0 0 1-1.4 0l-.934-.6a1.3 1.3 0 0 0-1.4 0l-.933.6a1.3 1.3 0 0 1-.7.2 1 1 0 0 1-1-1z" },
            Array.Empty<string>()),
        ["ShieldCheck"] = (new[] {
            "M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z",
            "m9 12 2 2 4-4" }, Array.Empty<string>()),
        ["Canvas"] = (new[] {
            "M4 3h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z",
            "M15 3h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1h-5a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z",
            "M15 14h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1h-5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z",
            "M4 14h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z" },
            Array.Empty<string>()),
        ["RefreshCw"] = (new[] {
            "M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8",
            "M21 3v5h-5",
            "M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16",
            "M8 16H3v5" }, Array.Empty<string>()),
        ["Gauge"] = (new[] {
            "m12 14 4-4", "M3.34 19a10 10 0 1 1 17.32 0" }, Array.Empty<string>()),
        ["SlidersHorizontal"] = (new[] {
            "M10 5H3", "M12 19H3", "M14 3v4", "M16 17v4",
            "M21 12h-9", "M21 19h-5", "M21 5h-7", "M8 10v4", "M8 12H3" },
            Array.Empty<string>()),
        ["ChevronRight"] = (new[] { "m9 18 6-6-6-6" }, Array.Empty<string>()),
        ["CircleHelp"] = (new[] {
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
            "M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3",
            "M12 17h.01" }, Array.Empty<string>()),
        ["Clock"] = (new[] {
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
            "M12 6v6l4 2" }, Array.Empty<string>()),
        ["Monitor"] = (new[] {
            "M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
            "M8 21h8", "M12 17v4" }, Array.Empty<string>()),
        ["Download"] = (new[] {
            "M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4",
            "m7 10 5 5 5-5", "M12 15V3" }, Array.Empty<string>()),
        ["Upload"] = (new[] {
            "M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4",
            "m17 8-5-5-5 5", "M12 3v12" }, Array.Empty<string>()),
        ["Layers"] = (new[] {
            "m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z",
            "m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65",
            "m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65" },
            Array.Empty<string>()),
        ["Info"] = (new[] {
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
            "M12 16v-4", "M12 8h.01" }, Array.Empty<string>()),
        ["Copy"] = (new[] {
            "M9 9h11a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2H9a2 2 0 0 1-2-2V11a2 2 0 0 1 2-2z",
            "M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" },
            Array.Empty<string>()),
        ["LogOut"] = (new[] {
            "m16 17 5-5-5-5", "M21 12H9",
            "M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4" }, Array.Empty<string>()),
        ["Ellipsis"] = (Array.Empty<string>(), new[] {
            "M11 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0",
            "M18 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0",
            "M4 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0" }),
    };

    private void Redraw()
    {
        Children.Clear();
        if (Icon == null || !Icons.TryGetValue(Icon, out var entry)) return;
        var brush = Stroke ?? new SolidColorBrush(
            ActualTheme == ElementTheme.Dark
                ? Color.FromArgb(255, 0xED, 0xF3, 0xFB)
                : Color.FromArgb(255, 0x20, 0x29, 0x38));
        var canvas = new Canvas { Width = 24, Height = 24 };
        foreach (var data in entry.Paths)
        {
            canvas.Children.Add(new Microsoft.UI.Xaml.Shapes.Path
            {
                Data = (Geometry)XamlBindingHelper.ConvertValue(typeof(Geometry), data),
                Stroke = brush,
                StrokeThickness = StrokeWidth,
                StrokeStartLineCap = PenLineCap.Round,
                StrokeEndLineCap = PenLineCap.Round,
                StrokeLineJoin = PenLineJoin.Round,
            });
        }
        foreach (var data in entry.Filled)
        {
            canvas.Children.Add(new Microsoft.UI.Xaml.Shapes.Path
            {
                Data = (Geometry)XamlBindingHelper.ConvertValue(typeof(Geometry), data),
                Fill = brush,
            });
        }
        Children.Add(new Viewbox { Stretch = Stretch.Uniform, Child = canvas });
    }
}

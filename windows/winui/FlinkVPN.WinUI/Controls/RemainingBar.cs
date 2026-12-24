using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>
/// Remaining-traffic bar, port of the Compose RemainingBar
/// (AccountSections.kt): 8dp rounded track #E7ECF3, fill is a
/// horizontal #286CF6 -> #72A9FF gradient. The stock WinUI
/// ProgressBar renders a hairline track, which read as a thin
/// rule next to Compose; this matches thickness and gradient.
/// Value is 0..100 like the ProgressBar it replaces.
/// </summary>
public sealed class RemainingBar : Grid
{
    public static readonly DependencyProperty ValueProperty =
        DependencyProperty.Register(nameof(Value), typeof(double),
            typeof(RemainingBar), new PropertyMetadata(0.0,
                (d, _) => ((RemainingBar)d).Relayout()));

    public double Value
    {
        get => (double)GetValue(ValueProperty);
        set => SetValue(ValueProperty, value);
    }

    private readonly Border _track = new()
    {
        Background = new SolidColorBrush(Color.FromArgb(255, 0xE7, 0xEC, 0xF3)),
    };
    private readonly Border _fill = new()
    {
        HorizontalAlignment = HorizontalAlignment.Left,
        Background = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(1, 0),
            GradientStops =
            {
                new GradientStop { Color = Color.FromArgb(255, 0x28, 0x6C, 0xF6), Offset = 0 },
                new GradientStop { Color = Color.FromArgb(255, 0x72, 0xA9, 0xFF), Offset = 1 },
            },
        },
    };

    public RemainingBar()
    {
        Height = 8;
        Children.Add(_track);
        Children.Add(_fill);
        SizeChanged += (_, _) => Relayout();
    }

    private void Relayout()
    {
        var h = ActualHeight > 0 ? ActualHeight : Height;
        var radius = new CornerRadius(h / 2);
        _track.CornerRadius = radius;
        _fill.CornerRadius = radius;
        var fraction = Math.Clamp(Value / 100.0, 0, 1);
        _fill.Width = fraction <= 0 ? 0 : Math.Max(h, ActualWidth * fraction);
    }
}

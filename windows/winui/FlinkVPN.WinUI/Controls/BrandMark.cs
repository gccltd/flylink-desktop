using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>
/// Original FlinkVPN F mark: the exact hand-drawn vector paths
/// from the approved badge, same source as the Compose BrandMark
/// (App.kt), cyan -> brand blue -> violet gradient. Replaces the
/// plain italic "F" text the shell used before round 6.
/// Paths live in the badge 1200 viewBox (F occupies
/// x 340..892, y 268..796); translated into a 552x528 canvas and
/// scaled by a Viewbox, so Width/Height set the rendered size.
/// </summary>
public sealed class BrandMark : Grid
{
    private const string TopBar =
        "M368 318 Q560 282 812 268 Q878 284 892 330 Q884 392 812 430 " +
        "Q640 444 520 446 Q462 478 420 486 Q356 448 340 388 Q342 344 368 318 Z";
    private const string Stem =
        "M446 518 Q580 496 696 488 Q748 512 758 552 Q742 610 664 638 " +
        "Q596 650 548 652 Q516 716 492 780 Q446 796 402 776 " +
        "Q378 742 398 684 Q424 596 446 518 Z";

    public BrandMark()
    {
        var brush = new LinearGradientBrush
        {
            MappingMode = BrushMappingMode.Absolute,
            StartPoint = new Windows.Foundation.Point(340, 268),
            EndPoint = new Windows.Foundation.Point(892, 796),
            GradientStops =
            {
                // Stops pulled toward violet so the small mark
                // reads blue-violet like Compose, not cyan.
                new GradientStop { Color = Color.FromArgb(255, 0x00, 0xD4, 0xFF), Offset = 0 },
                new GradientStop { Color = Color.FromArgb(255, 0x00, 0x6E, 0xFF), Offset = 0.12 },
                new GradientStop { Color = Color.FromArgb(255, 0x6E, 0x00, 0xFF), Offset = 0.45 },
            },
        };
        var canvas = new Canvas { Width = 552, Height = 528 };
        foreach (var data in new[] { TopBar, Stem })
        {
            canvas.Children.Add(new Microsoft.UI.Xaml.Shapes.Path
            {
                Data = (Geometry)XamlBindingHelper.ConvertValue(typeof(Geometry), data),
                Fill = brush,
                RenderTransform = new TranslateTransform { X = -340, Y = -268 },
            });
        }
        Children.Add(new Viewbox { Stretch = Stretch.Uniform, Child = canvas });
    }

    /// <summary>Gradient brush matching the mark, for wordmarks.</summary>
    public static LinearGradientBrush WordmarkBrush() => new()
    {
        StartPoint = new Windows.Foundation.Point(0, 0),
        EndPoint = new Windows.Foundation.Point(1, 0),
        GradientStops =
        {
            new GradientStop { Color = Color.FromArgb(255, 0x00, 0xA8, 0xFF), Offset = 0 },
            new GradientStop { Color = Color.FromArgb(255, 0x00, 0x6E, 0xFF), Offset = 0.55 },
            new GradientStop { Color = Color.FromArgb(255, 0x6E, 0x00, 0xFF), Offset = 1 },
        },
    };
}

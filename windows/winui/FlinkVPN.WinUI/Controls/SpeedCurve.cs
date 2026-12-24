using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using Windows.Foundation;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>Real sampled speed history curve (concept home):
/// filled polyline of the last N 1s samples, auto-scaled.</summary>
public sealed class SpeedCurve : Grid
{
    private readonly Polygon _fill = new();
    private readonly Polyline _line = new();
    private readonly List<double> _samples = new();
    public Color CurveColor { get; set; } = Color.FromArgb(255, 0x15, 0x5C, 0xFF);

    public SpeedCurve()
    {
        Children.Add(_fill);
        Children.Add(_line);
        SizeChanged += (_, _) => Redraw();
    }

    public void Push(double bytesPerSecond)
    {
        _samples.Add(bytesPerSecond);
        if (_samples.Count > 60) _samples.RemoveAt(0);
        Redraw();
    }

    public void Clear() { _samples.Clear(); Redraw(); }

    private void Redraw()
    {
        var w = ActualWidth; var h = ActualHeight;
        if (w <= 0 || h <= 0 || _samples.Count == 0)
        { _fill.Points.Clear(); _line.Points.Clear(); return; }
        var max = Math.Max(_samples.Max(), 1024);
        var pts = new PointCollection();
        // Stretch the samples we have across the full card
        // width (Yi: blank right half while history fills).
        if (_samples.Count == 1)
        {
            var y1 = h - 2 - (h - 6) * (_samples[0] / max);
            pts.Add(new Point(0, y1)); pts.Add(new Point(w, y1));
        }
        for (var i = 0; _samples.Count > 1 && i < _samples.Count; i++)
        {
            var x = w * i / (_samples.Count - 1.0);
            var y = h - 2 - (h - 6) * (_samples[i] / max);
            pts.Add(new Point(x, y));
        }
        _line.Points = pts;
        _line.Stroke = new SolidColorBrush(CurveColor);
        _line.StrokeThickness = 2;
        var fill = new PointCollection();
        foreach (var p in pts) fill.Add(p);
        fill.Add(new Point(pts[^1].X, h));
        fill.Add(new Point(pts[0].X, h));
        _fill.Points = fill;
        _fill.Fill = new SolidColorBrush(Color.FromArgb(56, CurveColor.R, CurveColor.G, CurveColor.B));
    }
}

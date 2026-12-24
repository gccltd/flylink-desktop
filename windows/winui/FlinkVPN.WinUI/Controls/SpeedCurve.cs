using System.Numerics;
using Microsoft.Graphics.Canvas;
using Microsoft.Graphics.Canvas.Brushes;
using Microsoft.Graphics.Canvas.Geometry;
using Microsoft.Graphics.Canvas.UI.Xaml;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>Speed history curve on official Microsoft Win2D
/// (CanvasControl, GPU Direct2D): smooth cubic path + gradient
/// fill of real 1s samples, stretched full card width.
/// Replaces the hand-drawn Polygon/Polyline (Yi 2026-12-24).</summary>
public sealed class SpeedCurve : Microsoft.UI.Xaml.Controls.Grid
{
    private readonly CanvasControl _canvas = new();
    private readonly List<double> _samples = new();
    public Color CurveColor { get; set; } =
        Color.FromArgb(255, 0x15, 0x5C, 0xFF);

    public SpeedCurve() { Children.Add(_canvas); _canvas.Draw += OnDraw; }

    public void Push(double bytesPerSecond)
    {
        _samples.Add(bytesPerSecond);
        if (_samples.Count > 60) _samples.RemoveAt(0);
        _canvas.Invalidate();
    }

    public void Clear() { _samples.Clear(); _canvas.Invalidate(); }

    private void OnDraw(CanvasControl sender, CanvasDrawEventArgs args)
    {
        var w = (float)sender.ActualWidth;
        var h = (float)sender.ActualHeight;
        if (w <= 0 || h <= 0 || _samples.Count == 0) return;
        var max = Math.Max(_samples.Max(), 1024);
        var pts = new Vector2[Math.Max(_samples.Count, 2)];
        for (var i = 0; i < pts.Length; i++)
        {
            var v = _samples[Math.Min(i, _samples.Count - 1)];
            pts[i] = new Vector2(
                w * i / (pts.Length - 1f),
                h - 2 - (h - 6) * (float)(v / max));
        }
        using var line = BuildPath(sender, pts, close: false, h);
        using var fillGeo = BuildPath(sender, pts, close: true, h);
        using var fillBrush = new CanvasLinearGradientBrush(sender,
            new[]
            {
                new CanvasGradientStop
                {
                    Position = 0,
                    Color = Color.FromArgb(90, CurveColor.R,
                        CurveColor.G, CurveColor.B),
                },
                new CanvasGradientStop
                {
                    Position = 1,
                    Color = Color.FromArgb(8, CurveColor.R,
                        CurveColor.G, CurveColor.B),
                },
            })
        {
            StartPoint = new Vector2(0, 0),
            EndPoint = new Vector2(0, h),
        };
        args.DrawingSession.FillGeometry(fillGeo, fillBrush);
        args.DrawingSession.DrawGeometry(line, CurveColor, 2f);
    }

    private static CanvasGeometry BuildPath(CanvasControl sender,
        Vector2[] pts, bool close, float h)
    {
        using var b = new CanvasPathBuilder(sender);
        b.BeginFigure(pts[0]);
        for (var i = 1; i < pts.Length; i++)
        {
            var p0 = pts[Math.Max(i - 2, 0)];
            var p1 = pts[i - 1];
            var p2 = pts[i];
            var p3 = pts[Math.Min(i + 1, pts.Length - 1)];
            b.AddCubicBezier(
                p1 + (p2 - p0) / 6f,
                p2 - (p3 - p1) / 6f,
                p2);
        }
        if (close)
        {
            b.AddLine(new Vector2(pts[^1].X, h));
            b.AddLine(new Vector2(pts[0].X, h));
            b.EndFigure(CanvasFigureLoop.Closed);
        }
        else b.EndFigure(CanvasFigureLoop.Open);
        return CanvasGeometry.CreatePath(b);
    }
}

using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>
/// Round7: Atlas animation restored. The static layer (gradient +
/// dotted continents + orbit ellipses) stays the pre-rendered
/// atlas.png bitmap — the same split Compose uses (staticCache
/// bitmap, meteors/waves redrawn per frame). This overlay draws
/// ONLY the moving parts, with the exact HomeAtlasGeometry
/// constants and formulae from HomeAtlasCanvas.kt:
/// three tilted orbits, five meteors (fading trail dots, breathing
/// radial glow, brand core), three sine wave layers along the
/// bottom, clocked at ~20 fps (Compose delay(50)).
///
/// Memory: every shape is created once and reused; a frame only
/// moves ~70 pre-created elements and rebuilds three wave path
/// geometries. No bitmaps, no per-frame element allocation, timer
/// stops when the page leaves the tree. Reduced motion
/// (AnimationsEnabled = false) renders the Compose still frame
/// (t = 8s) with no clock running.
/// </summary>
public sealed class AtlasOverlay : Canvas
{
    private sealed record MeteorDef(double Phase, double Scale);
    private sealed record OrbitDef(
        double Cx, double Cy, double Rx, double Ry, double Rot,
        double Speed, MeteorDef[] Meteors);
    private sealed record WaveDef(
        double Base, double Amp, double Len, double Speed,
        Color Fill, Color Line);

    // HomeAtlasGeometry.orbits, verbatim.
    private static readonly OrbitDef[] Orbits =
    {
        new(0.52, 0.46, 0.55, 0.21, -0.20, 0.055,
            new[] { new MeteorDef(0.12, 1.0), new MeteorDef(0.58, 0.8) }),
        new(0.50, 0.48, 0.49, 0.17, -0.30, -0.042,
            new[] { new MeteorDef(0.78, 0.9), new MeteorDef(0.33, 0.7) }),
        new(0.54, 0.44, 0.59, 0.26, -0.13, 0.032,
            new[] { new MeteorDef(0.92, 0.65) }),
    };

    // HomeAtlasGeometry.waveLayers, verbatim (fill/line alphas
    // folded into the colour).
    private static readonly WaveDef[] Waves =
    {
        new(0.875, 13, 0.9, 0.10,
            Color.FromArgb(87, 0xBA, 0xE0, 0xFD),
            Color.FromArgb(128, 0x7D, 0xBE, 0xFF)),
        new(0.915, 16, 0.65, -0.07,
            Color.FromArgb(77, 0x93, 0xCD, 0xFD),
            Color.FromArgb(140, 0x60, 0xAA, 0xFA)),
        new(0.95, 12, 0.5, 0.05,
            Color.FromArgb(66, 0x60, 0xAF, 0xFA),
            Color.FromArgb(153, 0x3B, 0x96, 0xF6)),
    };

    private const int TrailDots = 14; // Compose draws 26; 14 at
    // double spacing reads the same at chip scale, half the shapes.
    private const double StillFrameSeconds = 8.0;

    private sealed class MeteorShapes
    {
        public required OrbitDef Orbit;
        public required MeteorDef Meteor;
        public required Ellipse[] Trail;
        public required Ellipse Glow;
        public required Ellipse Core;
        public required Ellipse Centre;
    }

    private readonly List<MeteorShapes> _meteors = new();
    private readonly Microsoft.UI.Xaml.Shapes.Path[] _waveFills = new Microsoft.UI.Xaml.Shapes.Path[Waves.Length];
    private readonly Microsoft.UI.Xaml.Shapes.Path[] _waveLines = new Microsoft.UI.Xaml.Shapes.Path[Waves.Length];
    private readonly DispatcherTimer _timer = new()
    {
        Interval = TimeSpan.FromMilliseconds(50), // ~20 fps
    };
    private DateTimeOffset _start;
    private bool _animate = true;

    public AtlasOverlay()
    {
        IsHitTestVisible = false;
        var trailBrush = new SolidColorBrush(
            Color.FromArgb(255, 0x3B, 0x82, 0xF6));
        var glowBrush = new RadialGradientBrush
        {
            GradientStops =
            {
                new GradientStop
                {
                    Color = Color.FromArgb(242, 255, 255, 255),
                    Offset = 0,
                },
                new GradientStop
                {
                    Color = Color.FromArgb(217, 0x7D, 0xBE, 0xFF),
                    Offset = 0.25,
                },
                new GradientStop
                {
                    Color = Color.FromArgb(0, 0x3B, 0x82, 0xF6),
                    Offset = 1,
                },
            },
        };
        var coreBrush = new SolidColorBrush(
            Color.FromArgb(255, 0x15, 0x5C, 0xFF));
        var whiteBrush = new SolidColorBrush(Microsoft.UI.Colors.White);

        for (var i = 0; i < Waves.Length; i++)
        {
            var wave = Waves[i];
            // Fill and line are separate paths: stroking the
            // closed fill outline would draw the side/bottom
            // edges Compose never strokes.
            _waveFills[i] = new Microsoft.UI.Xaml.Shapes.Path
            {
                Fill = new LinearGradientBrush
                {
                    StartPoint = new Windows.Foundation.Point(0, 0),
                    EndPoint = new Windows.Foundation.Point(0, 1),
                    GradientStops =
                    {
                        new GradientStop { Color = wave.Fill, Offset = 0 },
                        new GradientStop
                        {
                            Color = Color.FromArgb(26, 0xDB, 0xF0, 0xFF),
                            Offset = 1,
                        },
                    },
                },
            };
            Children.Add(_waveFills[i]);
            _waveLines[i] = new Microsoft.UI.Xaml.Shapes.Path
            {
                Stroke = new SolidColorBrush(wave.Line),
                StrokeThickness = 1.2,
            };
            Children.Add(_waveLines[i]);
        }

        foreach (var orbit in Orbits)
        foreach (var meteor in orbit.Meteors)
        {
            var trail = new Ellipse[TrailDots];
            for (var k = 0; k < TrailDots; k++)
            {
                // Compose trail dot k (1..26): radius
                // 2.6*scale*(1-k/34), alpha (1-k/27)*0.45.
                // Sample every other k.
                var kk = (k + 1) * 2;
                var r = 2.6 * meteor.Scale * (1 - kk / 34.0);
                trail[k] = new Ellipse
                {
                    Width = r * 2,
                    Height = r * 2,
                    Fill = trailBrush,
                    Opacity = (1 - kk / 27.0) * 0.45,
                };
                Children.Add(trail[k]);
            }
            var glow = new Ellipse { Fill = glowBrush };
            var core = new Ellipse
            {
                Width = 3.1 * meteor.Scale * 2,
                Height = 3.1 * meteor.Scale * 2,
                Fill = coreBrush,
            };
            var centre = new Ellipse
            {
                Width = 1.3 * meteor.Scale * 2,
                Height = 1.3 * meteor.Scale * 2,
                Fill = whiteBrush,
            };
            Children.Add(glow);
            Children.Add(core);
            Children.Add(centre);
            _meteors.Add(new MeteorShapes
            {
                Orbit = orbit,
                Meteor = meteor,
                Trail = trail,
                Glow = glow,
                Core = core,
                Centre = centre,
            });
        }

        _timer.Tick += (_, _) => Draw(
            (DateTimeOffset.Now - _start).TotalSeconds);
        Loaded += (_, _) =>
        {
            _animate = new Windows.UI.ViewManagement.UISettings()
                .AnimationsEnabled;
            if (_animate)
            {
                _start = DateTimeOffset.Now;
                Draw(0);
                _timer.Start();
            }
            else
            {
                Draw(StillFrameSeconds);
            }
        };
        Unloaded += (_, _) => _timer.Stop();
        SizeChanged += (_, _) => Draw(_animate && _timer.IsEnabled
            ? (DateTimeOffset.Now - _start).TotalSeconds
            : StillFrameSeconds);
    }

    private static Windows.Foundation.Point OrbitPoint(
        OrbitDef orbit, double t, double w, double h)
    {
        var a = t * Math.PI * 2;
        var x = Math.Cos(a) * orbit.Rx * w;
        var y = Math.Sin(a) * orbit.Ry * h;
        var c = Math.Cos(orbit.Rot);
        var s = Math.Sin(orbit.Rot);
        return new Windows.Foundation.Point(
            orbit.Cx * w + x * c - y * s,
            orbit.Cy * h + x * s + y * c);
    }

    private static void Place(Ellipse e, Windows.Foundation.Point p)
    {
        SetLeft(e, p.X - e.Width / 2);
        SetTop(e, p.Y - e.Height / 2);
    }

    private void Draw(double now)
    {
        var w = ActualWidth;
        var h = ActualHeight;
        if (w <= 0 || h <= 0) return;

        for (var i = 0; i < Waves.Length; i++)
        {
            var layer = Waves[i];
            var fig = new PathFigure
            {
                StartPoint = new Windows.Foundation.Point(
                    0, WaveY(layer, 0, w, h, now)),
                IsClosed = true,
            };
            var lineFig = new PathFigure
            {
                StartPoint = fig.StartPoint,
            };
            // Compose steps x by 6px; 12px is visually identical
            // for these wavelengths and halves the segments.
            for (var x = 12.0; x < w; x += 12)
            {
                var pt = new Windows.Foundation.Point(
                    x, WaveY(layer, x, w, h, now));
                fig.Segments.Add(new LineSegment { Point = pt });
                lineFig.Segments.Add(new LineSegment { Point = pt });
            }
            var endPt = new Windows.Foundation.Point(
                w, WaveY(layer, w, w, h, now));
            fig.Segments.Add(new LineSegment { Point = endPt });
            lineFig.Segments.Add(new LineSegment { Point = endPt });
            fig.Segments.Add(new LineSegment
            {
                Point = new Windows.Foundation.Point(w, h),
            });
            fig.Segments.Add(new LineSegment
            {
                Point = new Windows.Foundation.Point(0, h),
            });
            var geo = new PathGeometry();
            geo.Figures.Add(fig);
            _waveFills[i].Data = geo;
            var lineGeo = new PathGeometry();
            lineGeo.Figures.Add(lineFig);
            _waveLines[i].Data = lineGeo;
        }

        foreach (var m in _meteors)
        {
            var dir = m.Orbit.Speed >= 0 ? 1 : -1;
            var raw = m.Meteor.Phase + now * m.Orbit.Speed;
            var t = ((raw % 1) + 1) % 1;
            for (var k = 0; k < TrailDots; k++)
            {
                var kk = (k + 1) * 2;
                Place(m.Trail[k], OrbitPoint(
                    m.Orbit, t - dir * kk * 0.0035, w, h));
            }
            var head = OrbitPoint(m.Orbit, t, w, h);
            var twinkle = 0.72 + 0.28 * Math.Sin(
                now * 6.2 + m.Meteor.Phase * 40);
            var glowR = 17 * m.Meteor.Scale * twinkle;
            m.Glow.Width = glowR * 2;
            m.Glow.Height = glowR * 2;
            Place(m.Glow, head);
            Place(m.Core, head);
            Place(m.Centre, head);
        }
    }

    private static double WaveY(
        WaveDef layer, double x, double w, double h, double now) =>
        h * layer.Base
        + Math.Sin(x / w * Math.PI * 2 * layer.Len
            + now * layer.Speed * Math.PI * 2) * layer.Amp
        + Math.Sin(x / w * Math.PI * 5.3
            - now * layer.Speed * 4.1) * layer.Amp * 0.28;
}

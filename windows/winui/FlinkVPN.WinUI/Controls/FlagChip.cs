using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Shapes;
using Windows.UI;

namespace FlinkVPN.WinUI.Controls;

/// <summary>
/// Code-drawn flag chip, port of the Compose NodeFlagChip: flags
/// are vectors (zero bitmap), derived from explicit region
/// metadata only. A region with no drawn flag shows its code
/// letters; no region shows a neutral globe, never a guessed
/// flag. (Windows does not render flag emoji, so the previous
/// TextBlock showed bare "JP" letters.)
/// </summary>
public sealed class FlagChip : Grid
{
    public static readonly DependencyProperty CodeProperty =
        DependencyProperty.Register(nameof(Code), typeof(string),
            typeof(FlagChip), new PropertyMetadata(null,
                (d, _) => ((FlagChip)d).Redraw()));

    /// <summary>ISO code, flag emoji, or region word.</summary>
    public string? Code
    {
        get => (string?)GetValue(CodeProperty);
        set => SetValue(CodeProperty, value);
    }

    public static readonly DependencyProperty IsCircleProperty =
        DependencyProperty.Register(nameof(IsCircle), typeof(bool),
            typeof(FlagChip), new PropertyMetadata(false,
                (d, _) => ((FlagChip)d).Redraw()));

    /// <summary>Round17 concept: circular flag (home node bar).</summary>
    public bool IsCircle
    {
        get => (bool)GetValue(IsCircleProperty);
        set => SetValue(IsCircleProperty, value);
    }

    private readonly Canvas _canvas = new();
    private Border? _bg;
    private Border? _gloss;

    private static readonly HashSet<string> Drawn = new()
    {
        "JP", "SG", "HK", "TW", "US", "KR", "GB", "DE", "FR", "NL",
        "CA", "AU", "NZ", "CN", "IN", "TH", "VN", "MY", "PH", "ID",
        "RU", "TR", "AE", "IT", "ES", "CH", "SE", "PL", "BR", "MX",
        "IE", "FI", "NO", "DK", "AT", "PT", "GR", "IL", "AR", "ZA",
        "MO",
    };

    // Input matching keys only (region word -> ISO code); the
    // chip displays the flag or code letters, never the word.
    // Chinese and English names both match, so a region parsed
    // or re-localized under either UI language still resolves.
    private static readonly Dictionary<string, string> RegionWords = new()
    {
        ["日本"] = "JP", ["新加坡"] = "SG", ["中国香港"] = "HK",
        ["香港"] = "HK", ["台湾"] = "TW", ["韩国"] = "KR",
        ["美国"] = "US", ["澳门"] = "MO", ["中国"] = "CN",
        ["英国"] = "GB", ["德国"] = "DE", ["法国"] = "FR",
        ["荷兰"] = "NL", ["加拿大"] = "CA", ["澳大利亚"] = "AU",
        ["澳洲"] = "AU", ["新西兰"] = "NZ", ["印度"] = "IN",
        ["泰国"] = "TH", ["越南"] = "VN", ["马来西亚"] = "MY",
        ["菲律宾"] = "PH", ["印度尼西亚"] = "ID", ["印尼"] = "ID",
        ["俄罗斯"] = "RU", ["土耳其"] = "TR", ["阿联酋"] = "AE",
        ["迪拜"] = "AE", ["意大利"] = "IT", ["西班牙"] = "ES",
        ["瑞士"] = "CH", ["瑞典"] = "SE", ["波兰"] = "PL",
        ["巴西"] = "BR", ["墨西哥"] = "MX", ["爱尔兰"] = "IE",
        ["芬兰"] = "FI", ["挪威"] = "NO", ["丹麦"] = "DK",
        ["奥地利"] = "AT", ["葡萄牙"] = "PT", ["希腊"] = "GR",
        ["以色列"] = "IL", ["阿根廷"] = "AR", ["南非"] = "ZA",
        ["Japan"] = "JP", ["Singapore"] = "SG",
        ["Hong Kong"] = "HK", ["Taiwan"] = "TW",
        ["South Korea"] = "KR", ["Korea"] = "KR",
        ["United States"] = "US", ["USA"] = "US",
        ["Macau"] = "MO", ["Macao"] = "MO", ["China"] = "CN",
        ["United Kingdom"] = "GB", ["UK"] = "GB",
        ["Germany"] = "DE", ["France"] = "FR",
        ["Netherlands"] = "NL", ["Canada"] = "CA",
        ["Australia"] = "AU", ["New Zealand"] = "NZ",
        ["India"] = "IN", ["Thailand"] = "TH",
        ["Vietnam"] = "VN", ["Malaysia"] = "MY",
        ["Philippines"] = "PH", ["Indonesia"] = "ID",
        ["Russia"] = "RU", ["Turkey"] = "TR",
        ["UAE"] = "AE", ["Dubai"] = "AE",
        ["Italy"] = "IT", ["Spain"] = "ES",
        ["Switzerland"] = "CH", ["Sweden"] = "SE",
        ["Poland"] = "PL", ["Brazil"] = "BR",
        ["Mexico"] = "MX", ["Ireland"] = "IE",
        ["Finland"] = "FI", ["Norway"] = "NO",
        ["Denmark"] = "DK", ["Austria"] = "AT",
        ["Portugal"] = "PT", ["Greece"] = "GR",
        ["Israel"] = "IL", ["Argentina"] = "AR",
        ["South Africa"] = "ZA",
    };

    public FlagChip()
    {
        // Border is sealed in WinUI; compose it inside a Grid.
        Children.Add(_bg = new Border
        {
            Background = new SolidColorBrush(Microsoft.UI.Colors.White),
            BorderBrush = new SolidColorBrush(Hex(0xD9E4F2)),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(8),
        });
        Children.Add(_canvas);
        // Round6 flag finish: soft top gloss + rounded hairline
        // over the square-clipped flag so corners read rounded
        // like the Compose chip instead of poking past the border.
        Children.Add(_gloss = new Border
        {
            CornerRadius = new CornerRadius(8),
            BorderBrush = new SolidColorBrush(Hex(0xC9D9EE)),
            BorderThickness = new Thickness(1),
            Background = new LinearGradientBrush
            {
                StartPoint = new Windows.Foundation.Point(0, 0),
                EndPoint = new Windows.Foundation.Point(0, 1),
                GradientStops =
                {
                    new GradientStop
                    {
                        Color = Color.FromArgb(46, 255, 255, 255), Offset = 0,
                    },
                    new GradientStop
                    {
                        Color = Color.FromArgb(0, 255, 255, 255), Offset = 0.45,
                    },
                    new GradientStop
                    {
                        Color = Color.FromArgb(18, 30, 60, 110), Offset = 1,
                    },
                },
            },
        });
        SizeChanged += (_, _) => Redraw();
    }

    public static string? Normalize(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var text = raw.Trim();
        // Flag emoji: two regional indicators U+1F1E6..U+1F1FF.
        var runes = text.EnumerateRunes().ToList();
        if (runes.Count >= 2 &&
            runes[0].Value is >= 0x1F1E6 and <= 0x1F1FF &&
            runes[1].Value is >= 0x1F1E6 and <= 0x1F1FF)
            return new string(new[]
            {
                (char)('A' + runes[0].Value - 0x1F1E6),
                (char)('A' + runes[1].Value - 0x1F1E6),
            });
        if (RegionWords.TryGetValue(text, out var code)) return code;
        foreach (var (word, c) in RegionWords)
            if (text.Contains(word)) return c;
        var upper = text.ToUpperInvariant();
        return upper.Length == 2 && upper.All(char.IsLetter) ? upper : null;
    }

    private static Color Hex(uint rgb) => Color.FromArgb(255,
        (byte)(rgb >> 16), (byte)(rgb >> 8), (byte)rgb);

    private void Redraw()
    {
        _canvas.Children.Clear();
        var w = ActualWidth;
        var h = ActualHeight;
        if (w <= 4 || h <= 4) return;
        var corner = new CornerRadius(IsCircle ? Math.Min(w, h) / 2 : 8);
        // UIElement.Clip is rectangle-only in WinUI; the circular
        // flag clips through the composition visual instead.
        var visual = ElementCompositionPreview.GetElementVisual(this);
        if (IsCircle)
        {
            var ellipse = visual.Compositor.CreateEllipseGeometry();
            ellipse.Center = new System.Numerics.Vector2(
                (float)(w / 2), (float)(h / 2));
            ellipse.Radius = new System.Numerics.Vector2(
                (float)(w / 2), (float)(h / 2));
            visual.Clip = visual.Compositor.CreateGeometricClip(ellipse);
        }
        else visual.Clip = null;
        if (_bg != null) _bg.CornerRadius = corner;
        if (_gloss != null) _gloss.CornerRadius = corner;
        var code = Normalize(Code);
        if (code == null)
        {
            var globe = new FontIcon
            {
                Glyph = "\uE774", // Globe
                FontSize = Math.Min(w, h) * 0.55,
                Foreground = new SolidColorBrush(Hex(0x8993A3)),
            };
            Canvas.SetLeft(globe, (w - globe.FontSize) / 2);
            Canvas.SetTop(globe, (h - globe.FontSize) / 2);
            _canvas.Children.Add(globe);
            return;
        }
        if (!Drawn.Contains(code))
        {
            var text = new TextBlock
            {
                Text = code,
                FontSize = h * 0.42,
                FontWeight = Microsoft.UI.Text.FontWeights.Medium,
                Foreground = new SolidColorBrush(Hex(0x155CFF)),
            };
            text.Measure(new Windows.Foundation.Size(w, h));
            Canvas.SetLeft(text, (w - text.DesiredSize.Width) / 2);
            Canvas.SetTop(text, (h - text.DesiredSize.Height) / 2);
            _canvas.Children.Add(text);
            return;
        }
        // Flag inset like Compose (chip padding + rounded clip).
        var inset = IsCircle ? 1.0 : 3.0;
        var fx = inset;
        var fy = inset;
        var fw = w - inset * 2;
        var fh = h - inset * 2;
        var flag = new Canvas
        {
            Width = fw,
            Height = fh,
            Clip = new RectangleGeometry
            {
                Rect = new Windows.Foundation.Rect(0, 0, fw, fh),
            },
        };
        Canvas.SetLeft(flag, fx);
        Canvas.SetTop(flag, fy);
        _canvas.Children.Add(flag);
        DrawFlag(flag, code, fw, fh);
    }

    private static void Rect(Canvas c, uint color, double x, double y,
        double w, double h)
    {
        var r = new Rectangle
        {
            Width = w,
            Height = h,
            Fill = new SolidColorBrush(Hex(color)),
        };
        Canvas.SetLeft(r, x);
        Canvas.SetTop(r, y);
        c.Children.Add(r);
    }

    private static void Circle(Canvas c, uint color, double cx, double cy,
        double radius)
    {
        var e = new Ellipse
        {
            Width = radius * 2,
            Height = radius * 2,
            Fill = new SolidColorBrush(Hex(color)),
        };
        Canvas.SetLeft(e, cx - radius);
        Canvas.SetTop(e, cy - radius);
        c.Children.Add(e);
    }

    private static void Stripes(Canvas c, double w, double h, params uint[] colors)
    {
        for (var i = 0; i < colors.Length; i++)
            Rect(c, colors[i], 0, h * i / colors.Length, w,
                h / colors.Length + 1);
    }

    private static void VStripes(Canvas c, double w, double h, params uint[] colors)
    {
        for (var i = 0; i < colors.Length; i++)
            Rect(c, colors[i], w * i / colors.Length, 0,
                w / colors.Length + 1, h);
    }

    private static void Star(Canvas c, double cx, double cy, double r, uint color)
    {
        var p = new Polygon { Fill = new SolidColorBrush(Hex(color)) };
        for (var i = 0; i < 10; i++)
        {
            var rad = i % 2 == 0 ? r : r * 0.45;
            var a = -Math.PI / 2 + i * Math.PI / 5;
            p.Points.Add(new Windows.Foundation.Point(
                cx + rad * Math.Cos(a), cy + rad * Math.Sin(a)));
        }
        c.Children.Add(p);
    }

    private static void Petal(Canvas c, double cx, double cy, double len,
        double wid, double angle, uint color)
    {
        var dx = Math.Cos(angle);
        var dy = Math.Sin(angle);
        var px = -dy;
        var py = dx;
        var tipX = cx + dx * len;
        var tipY = cy + dy * len;
        var fig = new PathFigure
        {
            StartPoint = new Windows.Foundation.Point(cx, cy),
            IsClosed = true,
        };
        fig.Segments.Add(new QuadraticBezierSegment
        {
            Point1 = new Windows.Foundation.Point(
                cx + dx * len * 0.45 + px * wid,
                cy + dy * len * 0.45 + py * wid),
            Point2 = new Windows.Foundation.Point(tipX, tipY),
        });
        fig.Segments.Add(new QuadraticBezierSegment
        {
            Point1 = new Windows.Foundation.Point(
                cx + dx * len * 0.45 - px * wid,
                cy + dy * len * 0.45 - py * wid),
            Point2 = new Windows.Foundation.Point(cx, cy),
        });
        var geo = new PathGeometry();
        geo.Figures.Add(fig);
        c.Children.Add(new Microsoft.UI.Xaml.Shapes.Path
        {
            Data = geo,
            Fill = new SolidColorBrush(Hex(color)),
        });
    }

    // Round7 flag detail: the simplified flags below were plain
    // circles / equal stripes / centred crosses. Helpers for the
    // real emblems at chip scale (still pure vector, few shapes).
    private static void Poly(Canvas c, uint color,
        params (double X, double Y)[] points)
    {
        var p = new Polygon { Fill = new SolidColorBrush(Hex(color)) };
        foreach (var (x, y) in points)
            p.Points.Add(new Windows.Foundation.Point(x, y));
        c.Children.Add(p);
    }

    private static void StrokeLine(Canvas c, uint color, double x1,
        double y1, double x2, double y2, double thickness)
    {
        c.Children.Add(new Line
        {
            X1 = x1, Y1 = y1, X2 = x2, Y2 = y2,
            Stroke = new SolidColorBrush(Hex(color)),
            StrokeThickness = thickness,
        });
    }

    private static void StarN(Canvas c, double cx, double cy,
        double r, int points, uint color)
    {
        var p = new Polygon { Fill = new SolidColorBrush(Hex(color)) };
        for (var i = 0; i < points * 2; i++)
        {
            var rad = i % 2 == 0 ? r : r * 0.45;
            var a = -Math.PI / 2 + i * Math.PI / points;
            p.Points.Add(new Windows.Foundation.Point(
                cx + rad * Math.Cos(a), cy + rad * Math.Sin(a)));
        }
        c.Children.Add(p);
    }

    /// <summary>Nordic cross: vertical bar shifted to the hoist,
    /// unlike the centred Cross() used before.</summary>
    private static void NordicCross(Canvas c, double w, double h,
        uint bg, uint fg, uint? accent = null)
    {
        Rect(c, bg, 0, 0, w, h);
        Rect(c, fg, 0, h * 0.38, w, h * 0.24);
        Rect(c, fg, w * 0.27, 0, w * 0.18, h);
        if (accent is { } a)
        {
            Rect(c, a, 0, h * 0.44, w, h * 0.12);
            Rect(c, a, w * 0.315, 0, w * 0.09, h);
        }
    }

    /// <summary>Union Jack in a canton (AU/NZ): diagonals under
    /// the white/red cross, scaled to the canton box.</summary>
    private static void UnionCanton(Canvas c, double w, double h)
    {
        Rect(c, 0x012169, 0, 0, w, h);
        var t = h * 0.20;
        Poly(c, 0xFFFFFF, (0, 0), (t, 0), (w, h - t), (w, h),
            (w - t, h), (0, t));
        Poly(c, 0xFFFFFF, (0, h), (0, h - t), (w - t, 0), (w, 0),
            (w, t), (t, h));
        var r = h * 0.07;
        Poly(c, 0xC8102E, (0, 0), (r, 0), (w, h - r), (w, h),
            (w - r, h), (0, r));
        Poly(c, 0xC8102E, (0, h), (0, h - r), (w - r, 0), (w, 0),
            (w, r), (r, h));
        Rect(c, 0xFFFFFF, 0, h * 0.34, w, h * 0.32);
        Rect(c, 0xFFFFFF, w * 0.40, 0, w * 0.20, h);
        Rect(c, 0xC8102E, 0, h * 0.41, w, h * 0.18);
        Rect(c, 0xC8102E, w * 0.445, 0, w * 0.11, h);
    }

    private static void DrawFlag(Canvas c, string code, double w, double h)
    {
        var cx = w / 2;
        var cy = h / 2;
        switch (code)
        {
            case "JP":
                Rect(c, 0xFFFFFF, 0, 0, w, h);
                Circle(c, 0xBC002D, cx, cy, h * 0.30);
                break;
            case "SG":
                Stripes(c, w, h, 0xEF3340, 0xFFFFFF);
                Circle(c, 0xFFFFFF, w * 0.17, h * 0.25, h * 0.17);
                Circle(c, 0xEF3340, w * 0.17 + h * 0.09, h * 0.25, h * 0.145);
                for (var i = 0; i < 5; i++)
                {
                    var a = -Math.PI / 2 + i * 2 * Math.PI / 5;
                    Star(c, w * 0.37 + h * 0.115 * Math.Cos(a),
                        h * 0.25 + h * 0.115 * Math.Sin(a), h * 0.062, 0xFFFFFF);
                }
                break;
            case "HK":
                Rect(c, 0xDE2910, 0, 0, w, h);
                for (var i = 0; i < 5; i++)
                {
                    var a = -Math.PI / 2 + i * 2 * Math.PI / 5;
                    Petal(c, cx, cy, h * 0.42, h * 0.21, a, 0xFFFFFF);
                    Circle(c, 0xDE2910, cx + h * 0.30 * Math.Cos(a),
                        cy + h * 0.30 * Math.Sin(a), h * 0.035);
                }
                break;
            case "TW":
                Rect(c, 0xFE0000, 0, 0, w, h);
                Rect(c, 0x000095, 0, 0, w * 0.5, h * 0.5);
                {
                    var sx = w * 0.25;
                    var sy = h * 0.25;
                    for (var i = 0; i < 12; i++)
                    {
                        var a = i * Math.PI / 6;
                        var dx = Math.Cos(a);
                        var dy = Math.Sin(a);
                        var ray = new Polygon
                        {
                            Fill = new SolidColorBrush(Hex(0xFFFFFF)),
                        };
                        ray.Points.Add(new(sx + dx * h * 0.215, sy + dy * h * 0.215));
                        ray.Points.Add(new(sx + dx * h * 0.10 - dy * h * 0.045,
                            sy + dy * h * 0.10 + dx * h * 0.045));
                        ray.Points.Add(new(sx + dx * h * 0.10 + dy * h * 0.045,
                            sy + dy * h * 0.10 - dx * h * 0.045));
                        c.Children.Add(ray);
                    }
                    Circle(c, 0x000095, sx, sy, h * 0.115);
                    Circle(c, 0xFFFFFF, sx, sy, h * 0.095);
                }
                break;
            case "US":
                for (var i = 0; i < 13; i++)
                    Rect(c, i % 2 == 0 ? 0xB22234u : 0xFFFFFFu, 0,
                        h * i / 13, w, h / 13 + 1);
                Rect(c, 0x3C3B6E, 0, 0, w * 0.42, h * 7 / 13);
                for (var row = 0; row < 5; row++)
                {
                    var cols = row % 2 == 0 ? 6 : 5;
                    for (var col = 0; col < cols; col++)
                    {
                        var fx = cols == 6 ? (col + 0.5) / 6 : (col + 1.0) / 6;
                        Circle(c, 0xFFFFFF, w * 0.42 * fx,
                            h * 7 / 13 * (row + 0.5) / 5, h * 0.030);
                    }
                }
                break;
            case "KR":
                Rect(c, 0xFFFFFF, 0, 0, w, h);
                {
                    var tr = h * 0.27;
                    Circle(c, 0xCD2E3A, cx, cy, tr);
                    // Blue lower half + S-curve bulges.
                    var half = new Microsoft.UI.Xaml.Shapes.Path
                    {
                        Fill = new SolidColorBrush(Hex(0x0047A0)),
                    };
                    var fig = new PathFigure
                    {
                        StartPoint = new(cx - tr, cy),
                        IsClosed = true,
                    };
                    fig.Segments.Add(new ArcSegment
                    {
                        Point = new(cx + tr, cy),
                        Size = new(tr, tr),
                        SweepDirection = SweepDirection.Clockwise,
                    });
                    var geo = new PathGeometry();
                    geo.Figures.Add(fig);
                    half.Data = geo;
                    c.Children.Add(half);
                    Circle(c, 0x0047A0, cx - tr / 2, cy, tr / 2);
                    Circle(c, 0xCD2E3A, cx + tr / 2, cy, tr / 2);
                    void Trigram(double tcx, double top, bool[] broken)
                    {
                        for (var i = 0; i < broken.Length; i++)
                        {
                            var y = top + i * h * 0.085;
                            if (broken[i])
                            {
                                Rect(c, 0x000000, tcx - w * 0.085, y, w * 0.07, h * 0.045);
                                Rect(c, 0x000000, tcx + w * 0.015, y, w * 0.07, h * 0.045);
                            }
                            else
                            {
                                Rect(c, 0x000000, tcx - w * 0.085, y, w * 0.17, h * 0.045);
                            }
                        }
                    }
                    Trigram(w * 0.15, h * 0.10, new[] { false, false, false });
                    Trigram(w * 0.85, h * 0.10, new[] { true, false, true });
                    Trigram(w * 0.15, h * 0.68, new[] { false, true, false });
                    Trigram(w * 0.85, h * 0.68, new[] { true, true, true });
                }
                break;
            case "MO":
                Rect(c, 0x00785E, 0, 0, w, h);
                {
                    var bx = w * 0.5;
                    var by = h * 0.76;
                    Petal(c, bx, by, h * 0.40, h * 0.13, -Math.PI / 2 - 1.0, 0xFFFFFF);
                    Petal(c, bx, by, h * 0.40, h * 0.13, -Math.PI / 2 + 1.0, 0xFFFFFF);
                    Petal(c, bx, by, h * 0.48, h * 0.15, -Math.PI / 2, 0xFFFFFF);
                    {
                        var arc = new Microsoft.UI.Xaml.Shapes.Path
                        {
                            Stroke = new SolidColorBrush(
                                Microsoft.UI.Colors.White),
                            StrokeThickness = h * 0.05,
                        };
                        var fig = new PathFigure
                        {
                            StartPoint = new(w * 0.30, h * 0.74),
                        };
                        fig.Segments.Add(new ArcSegment
                        {
                            Point = new(w * 0.70, h * 0.74),
                            Size = new(w * 0.20, h * 0.22),
                            SweepDirection = SweepDirection.Clockwise,
                        });
                        var geo = new PathGeometry();
                        geo.Figures.Add(fig);
                        arc.Data = geo;
                        c.Children.Add(arc);
                    }
                    for (var i = 0; i < 5; i++)
                    {
                        var a = Math.PI * (0.78 - i * 0.14);
                        Star(c, bx + w * 0.30 * Math.Cos(a),
                            h * 0.34 - h * 0.20 * Math.Sin(a),
                            i == 2 ? h * 0.060 : h * 0.045, 0xFFFFFF);
                    }
                }
                break;
            case "GB": UnionCanton(c, w, h); break;
            case "DE": Stripes(c, w, h, 0x000000, 0xDD0000, 0xFFCC00); break;
            case "FR": VStripes(c, w, h, 0x0055A4, 0xFFFFFF, 0xEF4135); break;
            case "NL": Stripes(c, w, h, 0xAE1C28, 0xFFFFFF, 0x21468B); break;
            case "CA":
                Rect(c, 0xFFFFFF, 0, 0, w, h);
                Rect(c, 0xFF0000, 0, 0, w * 0.25, h);
                Rect(c, 0xFF0000, w * 0.75, 0, w * 0.25, h);
                // Stylised 11-point maple leaf.
                {
                    (double, double)[] leaf =
                    {
                        (0, -1), (0.14, -0.55), (0.38, -0.78),
                        (0.34, -0.38), (0.62, -0.52), (0.50, -0.12),
                        (0.78, -0.08), (0.44, 0.22), (0.52, 0.55),
                        (0.16, 0.38), (0.10, 0.78), (0.10, 1),
                        (-0.10, 1), (-0.10, 0.78), (-0.16, 0.38),
                        (-0.52, 0.55), (-0.44, 0.22), (-0.78, -0.08),
                        (-0.50, -0.12), (-0.62, -0.52), (-0.34, -0.38),
                        (-0.38, -0.78), (-0.14, -0.55),
                    };
                    Poly(c, 0xFF0000, leaf.Select(pt =>
                        (cx + pt.Item1 * h * 0.34,
                         cy + pt.Item2 * h * 0.34)).ToArray());
                }
                break;
            case "AU":
                Rect(c, 0x00247D, 0, 0, w, h);
                UnionCanton(c, w * 0.5, h * 0.5);
                StarN(c, w * 0.25, h * 0.75, h * 0.16, 7, 0xFFFFFF);
                // Southern Cross.
                Star(c, w * 0.75, h * 0.16, h * 0.075, 0xFFFFFF);
                Star(c, w * 0.68, h * 0.42, h * 0.065, 0xFFFFFF);
                Star(c, w * 0.83, h * 0.40, h * 0.065, 0xFFFFFF);
                Star(c, w * 0.76, h * 0.62, h * 0.05, 0xFFFFFF);
                Star(c, w * 0.75, h * 0.84, h * 0.075, 0xFFFFFF);
                break;
            case "NZ":
                Rect(c, 0x00247D, 0, 0, w, h);
                UnionCanton(c, w * 0.5, h * 0.5);
                // Four red Southern Cross stars.
                Star(c, w * 0.75, h * 0.18, h * 0.085, 0xCC142B);
                Star(c, w * 0.67, h * 0.44, h * 0.075, 0xCC142B);
                Star(c, w * 0.84, h * 0.42, h * 0.075, 0xCC142B);
                Star(c, w * 0.75, h * 0.82, h * 0.085, 0xCC142B);
                break;
            case "CN":
                Rect(c, 0xDE2910, 0, 0, w, h);
                Star(c, w * 0.22, h * 0.28, h * 0.17, 0xFFDE00);
                Star(c, w * 0.40, h * 0.10, h * 0.06, 0xFFDE00);
                Star(c, w * 0.45, h * 0.24, h * 0.06, 0xFFDE00);
                Star(c, w * 0.45, h * 0.40, h * 0.06, 0xFFDE00);
                Star(c, w * 0.40, h * 0.53, h * 0.06, 0xFFDE00);
                break;
            case "IN":
                Stripes(c, w, h, 0xFF9933, 0xFFFFFF, 0x138808);
                Circle(c, 0x000080, cx, cy, h * 0.145);
                Circle(c, 0xFFFFFF, cx, cy, h * 0.115);
                for (var i = 0; i < 12; i++)
                {
                    var a = i * Math.PI / 6;
                    StrokeLine(c, 0x000080, cx, cy,
                        cx + h * 0.115 * Math.Cos(a),
                        cy + h * 0.115 * Math.Sin(a), h * 0.022);
                }
                Circle(c, 0x000080, cx, cy, h * 0.035);
                break;
            case "TH":
                Rect(c, 0xA51931, 0, 0, w, h / 6);
                Rect(c, 0xFFFFFF, 0, h / 6, w, h / 6);
                Rect(c, 0x2D2A4A, 0, h * 2 / 6, w, h * 2 / 6);
                Rect(c, 0xFFFFFF, 0, h * 4 / 6, w, h / 6);
                Rect(c, 0xA51931, 0, h * 5 / 6, w, h / 6 + 1);
                break;
            case "VN":
                Rect(c, 0xDA251D, 0, 0, w, h);
                Star(c, cx, cy, h * 0.18, 0xFFFF00);
                break;
            case "MY":
                for (var i = 0; i < 14; i++)
                    Rect(c, i % 2 == 0 ? 0xCC0001u : 0xFFFFFFu, 0,
                        h * i / 14, w, h / 14 + 1);
                Rect(c, 0x010066, 0, 0, w * 0.5, h * 8 / 14);
                Circle(c, 0xFFCC00, w * 0.17, h * 0.285, h * 0.19);
                Circle(c, 0x010066, w * 0.17 + h * 0.10, h * 0.285,
                    h * 0.16);
                StarN(c, w * 0.38, h * 0.285, h * 0.17, 14, 0xFFCC00);
                break;
            case "PH":
                Stripes(c, w, h, 0x0038A8, 0xCE1126);
                Poly(c, 0xFFFFFF, (0, 0), (w * 0.42, cy), (0, h));
                for (var i = 0; i < 8; i++)
                {
                    var a = i * Math.PI / 4;
                    StrokeLine(c, 0xFCD116,
                        w * 0.15 + h * 0.07 * Math.Cos(a),
                        cy + h * 0.07 * Math.Sin(a),
                        w * 0.15 + h * 0.15 * Math.Cos(a),
                        cy + h * 0.15 * Math.Sin(a), h * 0.035);
                }
                Circle(c, 0xFCD116, w * 0.15, cy, h * 0.075);
                Star(c, w * 0.07, h * 0.13, h * 0.055, 0xFCD116);
                Star(c, w * 0.07, h * 0.87, h * 0.055, 0xFCD116);
                Star(c, w * 0.34, cy, h * 0.055, 0xFCD116);
                break;
            case "ID": Stripes(c, w, h, 0xFF0000, 0xFFFFFF); break;
            case "RU": Stripes(c, w, h, 0xFFFFFF, 0x0039A6, 0xD52B1E); break;
            case "TR":
                Rect(c, 0xE30A17, 0, 0, w, h);
                Circle(c, 0xFFFFFF, w * 0.42, cy, h * 0.24);
                Circle(c, 0xE30A17, w * 0.48, cy, h * 0.19);
                Star(c, w * 0.68, cy, h * 0.13, 0xFFFFFF);
                break;
            case "AE":
                Stripes(c, w, h, 0x00732F, 0xFFFFFF, 0x000000);
                Rect(c, 0xFF0000, 0, 0, w * 0.30, h);
                break;
            case "IT": VStripes(c, w, h, 0x009246, 0xFFFFFF, 0xCE2B37); break;
            case "ES":
                Stripes(c, w, h, 0xAA151B, 0xF1BF00, 0xF1BF00, 0xAA151B);
                // Round8: shield with pointed base, quartered
                // castle/lion fields, crown, Pillars of Hercules.
                Poly(c, 0xAA151B, (w * 0.27, h * 0.30),
                    (w * 0.43, h * 0.30), (w * 0.43, h * 0.56),
                    (w * 0.35, h * 0.72), (w * 0.27, h * 0.56));
                Poly(c, 0xF1BF00, (w * 0.285, h * 0.32),
                    (w * 0.415, h * 0.32), (w * 0.415, h * 0.55),
                    (w * 0.35, h * 0.68), (w * 0.285, h * 0.55));
                Rect(c, 0xAA151B, w * 0.285, h * 0.32,
                    w * 0.065, h * 0.17);
                Rect(c, 0xAA151B, w * 0.35, h * 0.49,
                    w * 0.065, h * 0.10);
                Rect(c, 0xFFFFFF, w * 0.35, h * 0.32,
                    w * 0.065, h * 0.17);
                Circle(c, 0xAA151B, w * 0.382, h * 0.405, h * 0.045);
                Poly(c, 0xF1BF00, (w * 0.29, h * 0.30),
                    (w * 0.31, h * 0.22), (w * 0.335, h * 0.28),
                    (w * 0.35, h * 0.20), (w * 0.365, h * 0.28),
                    (w * 0.39, h * 0.22), (w * 0.41, h * 0.30));
                Rect(c, 0xFFFFFF, w * 0.225, h * 0.34,
                    w * 0.025, h * 0.32);
                Rect(c, 0xFFFFFF, w * 0.45, h * 0.34,
                    w * 0.025, h * 0.32);
                Rect(c, 0xF1BF00, w * 0.218, h * 0.30,
                    w * 0.039, h * 0.05);
                Rect(c, 0xF1BF00, w * 0.443, h * 0.30,
                    w * 0.039, h * 0.05);
                break;
            case "CH":
                Rect(c, 0xDA291C, 0, 0, w, h);
                Rect(c, 0xFFFFFF, cx - h * 0.10, cy - h * 0.31,
                    h * 0.20, h * 0.62);
                Rect(c, 0xFFFFFF, cx - h * 0.31, cy - h * 0.10,
                    h * 0.62, h * 0.20);
                break;
            case "SE": NordicCross(c, w, h, 0x006AA7, 0xFECC00); break;
            case "PL": Stripes(c, w, h, 0xFFFFFF, 0xDC143C); break;
            case "BR":
                Rect(c, 0x009C3B, 0, 0, w, h);
                Poly(c, 0xFFDF00, (cx, h * 0.08), (w * 0.88, cy),
                    (cx, h * 0.92), (w * 0.12, cy));
                Circle(c, 0x002776, cx, cy, h * 0.24);
                Poly(c, 0xFFFFFF,
                    (cx - h * 0.22, cy + h * 0.10),
                    (cx + h * 0.20, cy - h * 0.14),
                    (cx + h * 0.23, cy - h * 0.05),
                    (cx - h * 0.19, cy + h * 0.19));
                Circle(c, 0xFFFFFF, cx - h * 0.08, cy + h * 0.12,
                    h * 0.025);
                Circle(c, 0xFFFFFF, cx + h * 0.05, cy + h * 0.16,
                    h * 0.025);
                break;
            case "MX":
                VStripes(c, w, h, 0x006847, 0xFFFFFF, 0xCE1126);
                // Round8: eagle (spread wings + head + tail) on
                // prickly-pear cactus over water, snake in beak.
                Poly(c, 0x8A5A2B, (cx - h * 0.30, cy - h * 0.26),
                    (cx - h * 0.06, cy - h * 0.10),
                    (cx - h * 0.10, cy + h * 0.06),
                    (cx - h * 0.26, cy - h * 0.02));
                Poly(c, 0x8A5A2B, (cx + h * 0.30, cy - h * 0.26),
                    (cx + h * 0.06, cy - h * 0.10),
                    (cx + h * 0.10, cy + h * 0.06),
                    (cx + h * 0.26, cy - h * 0.02));
                Circle(c, 0x6D4520, cx, cy - h * 0.10, h * 0.11);
                Circle(c, 0x8A5A2B, cx + h * 0.10, cy - h * 0.22,
                    h * 0.07);
                Poly(c, 0xF6B40E, (cx + h * 0.16, cy - h * 0.24),
                    (cx + h * 0.24, cy - h * 0.20),
                    (cx + h * 0.16, cy - h * 0.16));
                StrokeLine(c, 0x2E7D32, cx + h * 0.20, cy - h * 0.18,
                    cx + h * 0.26, cy - h * 0.02, h * 0.035);
                Poly(c, 0x6D4520, (cx - h * 0.09, cy + h * 0.02),
                    (cx + h * 0.09, cy + h * 0.02),
                    (cx + h * 0.05, cy + h * 0.20),
                    (cx - h * 0.05, cy + h * 0.20));
                Circle(c, 0x2E7D32, cx - h * 0.13, cy + h * 0.16,
                    h * 0.09);
                Circle(c, 0x2E7D32, cx + h * 0.13, cy + h * 0.16,
                    h * 0.09);
                Circle(c, 0x2E7D32, cx, cy + h * 0.20, h * 0.10);
                Poly(c, 0x74ACDF, (cx - h * 0.28, cy + h * 0.34),
                    (cx + h * 0.28, cy + h * 0.34),
                    (cx + h * 0.20, cy + h * 0.42),
                    (cx - h * 0.20, cy + h * 0.42));
                break;
            case "IE": VStripes(c, w, h, 0x169B62, 0xFFFFFF, 0xFF883E); break;
            case "FI": NordicCross(c, w, h, 0xFFFFFF, 0x002F6C); break;
            case "NO": NordicCross(c, w, h, 0xBA0C2F, 0xFFFFFF, 0x00205B); break;
            case "DK": NordicCross(c, w, h, 0xC8102E, 0xFFFFFF); break;
            case "AT": Stripes(c, w, h, 0xED2939, 0xFFFFFF, 0xED2939); break;
            case "PT":
                Rect(c, 0xDA291C, 0, 0, w, h);
                Rect(c, 0x046A38, 0, 0, w * 0.4, h);
                // Round8: armillary sphere bands + quina shield
                // with five blue dots in cross.
                Circle(c, 0xFFE900, w * 0.4, cy, h * 0.26);
                StrokeLine(c, 0xC9A227, w * 0.4 - h * 0.24, cy,
                    w * 0.4 + h * 0.24, cy, h * 0.035);
                StrokeLine(c, 0xC9A227, w * 0.4, cy - h * 0.24,
                    w * 0.4, cy + h * 0.24, h * 0.035);
                StrokeLine(c, 0xC9A227, w * 0.4 - h * 0.18,
                    cy - h * 0.18, w * 0.4 + h * 0.18,
                    cy + h * 0.18, h * 0.03);
                Poly(c, 0xDA291C, (w * 0.4 - h * 0.12, cy - h * 0.16),
                    (w * 0.4 + h * 0.12, cy - h * 0.16),
                    (w * 0.4 + h * 0.12, cy + h * 0.06),
                    (w * 0.4, cy + h * 0.18),
                    (w * 0.4 - h * 0.12, cy + h * 0.06));
                Poly(c, 0xFFFFFF, (w * 0.4 - h * 0.08, cy - h * 0.12),
                    (w * 0.4 + h * 0.08, cy - h * 0.12),
                    (w * 0.4 + h * 0.08, cy + h * 0.04),
                    (w * 0.4, cy + h * 0.13),
                    (w * 0.4 - h * 0.08, cy + h * 0.04));
                Circle(c, 0x002776, w * 0.4, cy - h * 0.02, h * 0.035);
                Circle(c, 0x002776, w * 0.4 - h * 0.055, cy - h * 0.02,
                    h * 0.028);
                Circle(c, 0x002776, w * 0.4 + h * 0.055, cy - h * 0.02,
                    h * 0.028);
                Circle(c, 0x002776, w * 0.4, cy - h * 0.085, h * 0.028);
                Circle(c, 0x002776, w * 0.4, cy + h * 0.045, h * 0.028);
                break;
            case "GR":
                for (var i = 0; i < 9; i++)
                    Rect(c, i % 2 == 0 ? 0x0D5EAFu : 0xFFFFFFu, 0,
                        h * i / 9, w, h / 9 + 1);
                Rect(c, 0x0D5EAF, 0, 0, h * 5 / 9, h * 5 / 9);
                Rect(c, 0xFFFFFF, 0, h * 2 / 9, h * 5 / 9, h / 9);
                Rect(c, 0xFFFFFF, h * 2 / 9, 0, h / 9, h * 5 / 9);
                break;
            case "IL":
                Rect(c, 0xFFFFFF, 0, 0, w, h);
                Rect(c, 0x0038B8, 0, h * 0.14, w, h * 0.14);
                Rect(c, 0x0038B8, 0, h * 0.72, w, h * 0.14);
                {
                    var r = h * 0.20;
                    foreach (var flip in new[] { 1, -1 })
                    {
                        var tri = new Polygon
                        {
                            Stroke = new SolidColorBrush(Hex(0x0038B8)),
                            StrokeThickness = h * 0.045,
                        };
                        for (var i = 0; i < 3; i++)
                        {
                            var a = -Math.PI / 2 * flip
                                + i * 2 * Math.PI / 3;
                            tri.Points.Add(
                                new Windows.Foundation.Point(
                                    cx + r * Math.Cos(a),
                                    cy + r * Math.Sin(a)));
                        }
                        c.Children.Add(tri);
                    }
                }
                break;
            case "AR":
                Stripes(c, w, h, 0x74ACDF, 0xFFFFFF, 0x74ACDF);
                for (var i = 0; i < 8; i++)
                {
                    var a = i * Math.PI / 4;
                    StrokeLine(c, 0xF6B40E,
                        cx + h * 0.09 * Math.Cos(a),
                        cy + h * 0.09 * Math.Sin(a),
                        cx + h * 0.17 * Math.Cos(a),
                        cy + h * 0.17 * Math.Sin(a), h * 0.04);
                }
                Circle(c, 0xF6B40E, cx, cy, h * 0.10);
                break;
            case "ZA":
                Rect(c, 0xE03C31, 0, 0, w, h * 0.5);
                Rect(c, 0x001489, 0, h * 0.5, w, h * 0.5 + 1);
                // White fimbriation Y, then green Y inside it.
                Poly(c, 0xFFFFFF, (0, 0), (w * 0.16, 0),
                    (w * 0.44, h * 0.36), (w, h * 0.36),
                    (w, h * 0.64), (w * 0.44, h * 0.64),
                    (w * 0.16, h), (0, h), (w * 0.30, cy));
                Poly(c, 0x007749, (0, h * 0.05), (w * 0.13, h * 0.05),
                    (w * 0.43, h * 0.41), (w, h * 0.41),
                    (w, h * 0.59), (w * 0.43, h * 0.59),
                    (w * 0.13, h * 0.95), (0, h * 0.95),
                    (w * 0.27, cy));
                Poly(c, 0xFFB81C, (0, h * 0.14), (w * 0.24, cy),
                    (0, h * 0.86));
                Poly(c, 0x000000, (0, h * 0.20), (w * 0.20, cy),
                    (0, h * 0.80));
                break;
            default:
                Rect(c, 0xEEF6FF, 0, 0, w, h);
                break;
        }
    }
}

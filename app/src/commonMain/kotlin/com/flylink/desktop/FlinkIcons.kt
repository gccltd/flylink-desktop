package com.flylink.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * App icon system (Yi 2026-12-21: replace the in-app icons with
 * open-source liquid-glass style icons).
 *
 * Glyphs are Lucide icons (https://lucide.dev), ISC licensed with
 * the Feather-derived subset under MIT — both permit commercial
 * use, modification and redistribution with the notices kept.
 * The full licence text ships in docs/licenses/LUCIDE-LICENSE.txt
 * and the notices are reproduced in THIRD-PARTY-NOTICES.md.
 * Only the path data of the icons actually used is vendored here
 * (24x24 viewBox, 2-unit round stroke, exactly as upstream);
 * circles/rects/lines from the upstream SVGs are written as the
 * equivalent path data.
 *
 * The liquid-glass treatment is ours, rendered in Compose: a
 * translucent gradient tile, a bright highlight edge and a soft
 * specular sheen across the top — no shadow, so icons never add
 * a second shadow layer (Yi 2026-12-21 shadow unification).
 * Small inline glyphs (input fields, chevrons, window controls)
 * stay bare Lucide strokes; a glass tile at 14-20dp would only
 * muddy them.
 *
 * Brand marks are NOT replaced: the original F+FlinkVPN logo and
 * the Telegram/GitHub capsule marks stay as they were.
 */
enum class FlinkIcon(internal val paths: List<String>, internal val filledPaths: List<String> = emptyList()) {
    House(listOf(
        "M15 21v-8a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v8",
        "M3 10a2 2 0 0 1 .709-1.528l7-6a2 2 0 0 1 2.582 0l7 6A2 2 0 0 1 21 10v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z",
    )),
    Globe(listOf(
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
        "M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20",
        "M2 12h20",
    )),
    CircleUserRound(listOf(
        "M17.925 20.056a6 6 0 0 0-11.851.001",
        "M8 11a4 4 0 1 0 8 0a4 4 0 1 0-8 0",
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
    )),
    Settings(listOf(
        "M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915",
        "M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0",
    )),
    Mail(listOf(
        "m22 7-8.991 5.727a2 2 0 0 1-2.009 0L2 7",
        "M4 4h16a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
    )),
    Lock(listOf(
        "M5 11h14a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2z",
        "M7 11V7a5 5 0 0 1 10 0v4",
    )),
    Eye(listOf(
        "M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0",
        "M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0",
    )),
    EyeOff(listOf(
        "M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.8 10.8 0 0 1-1.444 2.49",
        "M14.084 14.158a3 3 0 0 1-4.242-4.242",
        "M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143",
        "m2 2 20 20",
    )),
    Hash(listOf(
        "M4 9h16", "M4 15h16", "M10 3 8 21", "M16 3l-2 18",
    )),
    Search(listOf(
        "m21 21-4.34-4.34",
        "M3 11a8 8 0 1 0 16 0a8 8 0 1 0-16 0",
    )),
    UserRound(listOf(
        "M7 8a5 5 0 1 0 10 0a5 5 0 1 0-10 0",
        "M20 21a8 8 0 0 0-16 0",
    )),
    Power(listOf(
        "M12 2v10",
        "M18.4 6.6a9 9 0 1 1-12.77.04",
    )),
    Rocket(listOf(
        "M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5",
        "M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09",
        "M9 12a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.4 22.4 0 0 1-4 2z",
        "M9 12H4s.55-3.03 2-4c1.62-1.08 5 .05 5 .05",
    )),
    PanelBottom(listOf(
        "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
        "M3 15h18",
    )),
    Shield(listOf(
        "M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z",
    )),
    Earth(listOf(
        "M21.54 15H17a2 2 0 0 0-2 2v4.54",
        "M7 3.34V5a3 3 0 0 0 3 3 2 2 0 0 1 2 2c0 1.1.9 2 2 2a2 2 0 0 0 2-2c0-1.1.9-2 2-2h3.17",
        "M11 21.95V18a2 2 0 0 0-2-2 2 2 0 0 1-2-2v-1a2 2 0 0 0-2-2H2.05",
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
    )),
    Palette(
        listOf(
            "M12 22a1 1 0 0 1 0-20 10 9 0 0 1 10 9 5 5 0 0 1-5 5h-2.25a1.75 1.75 0 0 0-1.4 2.8l.3.4a1.75 1.75 0 0 1-1.4 2.8z",
        ),
        filledPaths = listOf(
            "M13 6.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
            "M17 10.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
            "M6 12.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
            "M8 7.5a.5.5 0 1 0 1 0a.5.5 0 1 0-1 0",
        ),
    ),
    Info(listOf(
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
        "M12 16v-4",
        "M12 8h.01",
    )),
    CircleHelp(listOf(
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
        "M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3",
        "M12 17h.01",
    )),
    Package(listOf(
        "M11 21.73a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16V8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73z",
        "M12 22V12",
        "M3.29 7 12 12l8.71-5",
        "m7.5 4.27 9 5.15",
    )),
    Gift(listOf(
        "M12 7v14",
        "M20 11v8a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-8",
        "M7.5 7a1 1 0 0 1 0-5A4.8 8 0 0 1 12 7a4.8 8 0 0 1 4.5-5 1 1 0 0 1 0 5",
        "M4 7h16a1 1 0 0 1 1 1v2a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z",
    )),
    Wallet(listOf(
        "M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 0 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1",
        "M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4",
    )),
    UserPlus(listOf(
        "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2",
        "M5 7a4 4 0 1 0 8 0a4 4 0 1 0-8 0",
        "M19 8v6", "M22 11h-6",
    )),
    ReceiptText(listOf(
        "M13 16H8", "M14 8H8", "M16 12H8",
        "M4 3a1 1 0 0 1 1-1 1.3 1.3 0 0 1 .7.2l.933.6a1.3 1.3 0 0 0 1.4 0l.934-.6a1.3 1.3 0 0 1 1.4 0l.933.6a1.3 1.3 0 0 0 1.4 0l.933-.6a1.3 1.3 0 0 1 1.4 0l.934.6a1.3 1.3 0 0 0 1.4 0l.933-.6A1.3 1.3 0 0 1 19 2a1 1 0 0 1 1 1v18a1 1 0 0 1-1 1 1.3 1.3 0 0 1-.7-.2l-.933-.6a1.3 1.3 0 0 0-1.4 0l-.934.6a1.3 1.3 0 0 1-1.4 0l-.933-.6a1.3 1.3 0 0 0-1.4 0l-.933.6a1.3 1.3 0 0 1-1.4 0l-.934-.6a1.3 1.3 0 0 0-1.4 0l-.933.6a1.3 1.3 0 0 1-.7.2 1 1 0 0 1-1-1z",
    )),
    ShieldCheck(listOf(
        "M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z",
        "m9 12 2 2 4-4",
    )),
    SlidersHorizontal(listOf(
        "M10 5H3", "M12 19H3", "M14 3v4", "M16 17v4",
        "M21 12h-9", "M21 19h-5", "M21 5h-7", "M8 10v4", "M8 12H3",
    )),
    X(listOf("M18 6 6 18", "m6 6 12 12")),
    Check(listOf("M20 6 9 17l-5-5")),
    ChevronDown(listOf("m6 9 6 6 6-6")),
    // Lucide "type" (font management).
    Type(listOf("M4 7V4h16v3", "M9 20h6", "M12 4v16")),
    ChevronRight(listOf("m9 18 6-6-6-6")),
    RefreshCw(listOf(
        "M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8",
        "M21 3v5h-5",
        "M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16",
        "M8 16H3v5",
    )),
    // Lucide "gauge": latency-test entry on the nodes page.
    Gauge(listOf(
        "m12 14 4-4",
        "M3.34 19a10 10 0 1 1 17.32 0",
    )),
    ArrowUpRight(listOf("M7 7h10v10", "M7 17 17 7")),
    // Lucide "download" (update capsule button).
    Download(listOf(
        "M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4",
        "m7 10 5 5 5-5",
        "M12 15V3",
    )),
    CircleCheck(listOf(
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
        "m16 9-5.5 5.5L8 12",
    )),
    Monitor(listOf(
        "M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
        "M8 21h8", "M12 17v4",
    )),
    Languages(listOf(
        "m5 8 6 6", "m4 14 6-6 2-3", "M2 5h12", "M7 2h1",
        "m22 22-5-10-5 10", "M14 18h6",
    )),
    LogOut(listOf(
        "m16 17 5-5-5-5", "M21 12H9",
        "M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4",
    )),
    ExternalLink(listOf(
        "M15 3h6v6", "M10 14 21 3",
        "M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6",
    )),
    Copy(listOf(
        "M10 8h10a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H10a2 2 0 0 1-2-2V10a2 2 0 0 1 2-2z",
        "M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2",
    )),
    Plus(listOf("M5 12h14", "M12 5v14")),
    Minus(listOf("M5 12h14")),
    Square(listOf(
        "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
    )),
    ArrowLeft(listOf("m12 19-7-7 7-7", "M19 12H5")),
    Wifi(listOf(
        "M12 20h.01",
        "M2 8.82a15 15 0 0 1 20 0",
        "M5 12.859a10 10 0 0 1 14 0",
        "M8.5 16.429a5 5 0 0 1 7 0",
    )),
    ArrowUpDown(listOf(
        "m21 16-4 4-4-4", "M17 20V4", "m3 8 4-4 4 4", "M7 4v16",
    )),
    Clock(listOf(
        "M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0",
        "M12 6v6l4 2",
    )),
    Ellipsis(
        emptyList(),
        filledPaths = listOf(
            "M11 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0",
            "M18 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0",
            "M4 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0",
        ),
    ),
    Maximize2(listOf(
        "M15 3h6v6", "m21 3-7 7", "m3 21 7-7", "M9 21H3v-6",
    )),
    // Lucide "layout-grid" (web-services section header, v0.1.16).
    Canvas(listOf(
        "M4 3h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z",
        "M15 3h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1h-5a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z",
        "M15 14h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1h-5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z",
        "M4 14h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z",
    )),
    Zap(listOf(
        "M15.914 4a1.5 1.5 0 0 0-2.474-1.561l-9 9A1.5 1.5 0 0 0 5.5 14h4.002a.5.5 0 0 1 .471.666L8.086 20a1.5 1.5 0 0 0 2.475 1.56l9-9A1.5 1.5 0 0 0 18.5 10h-3.997a.5.5 0 0 1-.472-.667z",
    )),
}

/** Bare Lucide glyph at [sizeDp], stroked in [color]. */
@Composable
internal fun FlinkIconGlyph(
    icon: FlinkIcon,
    sizeDp: Int,
    color: Color,
    strokeWidth: Float = 2f,
    filled: Boolean = false,
) {
    val paths = remember(icon) {
        icon.paths.map { PathParser().parsePathString(it).toPath() }
    }
    val filledPaths = remember(icon) {
        icon.filledPaths.map { PathParser().parsePathString(it).toPath() }
    }
    Canvas(Modifier.size(sizeDp.dp)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
            paths.forEach { path ->
                if (filled) drawPath(path, color) else drawPath(path, color, style = stroke)
            }
            filledPaths.forEach { drawPath(it, color) }
        }
    }
}

/**
 * Liquid-glass icon tile: translucent gradient, highlight edge,
 * specular sheen, Lucide glyph centred. No shadow of its own —
 * the surface it sits on already carries the one soft shadow.
 * [emphasised] is the selected/active state (stronger brand tint).
 */
@Composable
internal fun LiquidGlassIcon(
    icon: FlinkIcon,
    tileDp: Int,
    glyphDp: Int,
    tint: Color,
    emphasised: Boolean = false,
) {
    val shape = RoundedCornerShape((tileDp * 0.32f).dp)
    Box(
        Modifier.size(tileDp.dp)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = if (emphasised) 0.85f else 0.65f),
                        FlinkColors.Brand.copy(alpha = if (emphasised) 0.28f else 0.12f),
                    ),
                ),
            )
            .border(1.dp, FlinkColors.GlassStroke, shape),
        contentAlignment = Alignment.Center,
    ) {
        // Specular sheen: light catching the top of the glass.
        Canvas(Modifier.size(tileDp.dp)) {
            drawOval(
                brush = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = 0.55f), Color.White.copy(alpha = 0f)),
                ),
                topLeft = Offset(size.width * 0.08f, size.height * 0.02f),
                size = Size(size.width * 0.84f, size.height * 0.42f),
            )
        }
        FlinkIconGlyph(icon, glyphDp, tint, strokeWidth = 2.1f)
    }
}

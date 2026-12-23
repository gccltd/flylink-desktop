package com.flylink.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Home connection-area background, code-drawn (Yi 2026-12-21 atlas
 * canvas concept, ported 2026-12-22): dotted world map sampled from
 * simplified continent polygons, three tilted elliptical orbits
 * with five meteors (trails + breathing glow), and three sine wave
 * layers along the bottom. Replaces the static atlas.jpg strip;
 * no bitmap is involved, so it stays crisp at any window size and
 * the meteors actually move.
 *
 * Performance: the land dots are sampled once (2.1 degree grid,
 * cached in [HomeAtlasGeometry.dots]); each frame only draws the
 * cached dots, the orbit paths, the meteor trails and the waves.
 * The clock is frame-driven and stops when Home leaves composition.
 *
 * Reduced motion: [animate] = false renders one still frame at the
 * same instant the HTML concept uses (t = 8s), no clock running.
 */
@Composable
fun HomeAtlasBackground(modifier: Modifier = Modifier, animate: Boolean = true) {
    var seconds by remember { mutableFloatStateOf(if (animate) 0f else STILL_FRAME_SECONDS) }
    if (animate) {
        LaunchedEffect(Unit) {
            var startMs = -1L
            while (true) {
                withFrameMillis { frameMs ->
                    if (startMs < 0L) startMs = frameMs
                    seconds = (frameMs - startMs) / 1000f
                }
                // ~20 fps is plenty for slow meteors/waves and
                // cuts per-frame allocation churn (v0.1.17
                // memory): at 60 fps the dot map + paths were
                // redrawn and reallocated every frame.
                delay(50L)
            }
        }
    }
    // Static layer cache (v0.1.17 memory): gradient + dot map +
    // orbit ellipses never change between frames, so they are
    // rasterised once per panel size into one bitmap and blitted;
    // only meteors and waves redraw per frame.
    var staticCache by remember { mutableStateOf<Pair<IntSize, ImageBitmap>?>(null) }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val now = seconds
        val pixelSize = IntSize(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1))
        val cached = staticCache
        val staticBitmap = if (cached != null && cached.first == pixelSize) {
            cached.second
        } else {
            val bitmap = ImageBitmap(pixelSize.width, pixelSize.height)
            CanvasDrawScope().draw(
                density = this,
                layoutDirection = layoutDirection,
                canvas = ComposeCanvas(bitmap),
                size = size,
            ) {
                drawRect(
                    Brush.linearGradient(
                        listOf(Color.White, Color(0xFFF4F9FF), Color(0xFFE8F3FE)),
                        start = Offset.Zero,
                        end = Offset(w, h),
                    ),
                )
                drawDotMap(w, h)
                drawOrbitEllipses(w, h)
            }
            staticCache = pixelSize to bitmap
            bitmap
        }
        drawImage(staticBitmap)
        drawMeteors(w, h, now)
        drawWaves(w, h, now)
    }
}

private const val STILL_FRAME_SECONDS = 8f

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDotMap(w: Float, h: Float) {
    // Map occupies the upper area; dots fade out around the centre
    // power-button zone so the button stays readable (concept
    // drawMap: alpha 0.46 * fade, radius 1.4 at 1120px design width;
    // radius scales with panel width, clamped for small windows).
    val mx = w * 0.01f
    val my = h * 0.02f
    val mw = w * 0.98f
    val mh = h * 0.66f
    val cx = w * 0.50f
    val cy = h * 0.46f
    val radius = (w / 920f * 1.4f).coerceIn(1f, 2.2f)
    val dotColor = Color(0xFF7FB2F2)
    for (dot in HomeAtlasGeometry.dots) {
        val x = mx + (dot.lon + 180f) / 360f * mw
        val y = my + (80f - dot.lat) / 140f * mh
        val d = hypot((x - cx) / (w * 0.26f), (y - cy) / (h * 0.26f))
        val fade = ((d - 0.5f) / 0.7f).coerceIn(0.16f, 1f)
        drawCircle(dotColor, radius = radius, center = Offset(x, y), alpha = 0.46f * fade)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawOrbitEllipses(
    w: Float,
    h: Float,
) {
    val orbitColor = Color(0xFF6096EB)
    for (orbit in HomeAtlasGeometry.orbits) {
        val path = Path()
        for (i in 0..140) {
            val p = HomeAtlasGeometry.orbitPoint(orbit, i / 140f, w, h)
            if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
        }
        path.close()
        drawPath(path, orbitColor, alpha = 0.26f, style = Stroke(width = 1f))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMeteors(
    w: Float,
    h: Float,
    now: Float,
) {
    val trailColor = Color(0xFF3B82F6)
    for (orbit in HomeAtlasGeometry.orbits) {
        val dir = if (orbit.speed >= 0f) 1f else -1f
        for (meteor in orbit.meteors) {
            val t = HomeAtlasGeometry.meteorPhase(meteor, orbit, now)
            // Trail: 26 fading dots behind the head, opposite the
            // direction of travel (concept drawOrbits).
            for (k in 26 downTo 1) {
                val p = HomeAtlasGeometry.orbitPoint(orbit, t - dir * k * 0.0035f, w, h)
                drawCircle(
                    trailColor,
                    radius = 2.6f * meteor.scale * (1f - k / 34f),
                    center = p,
                    alpha = (1f - k / 27f) * 0.45f,
                )
            }
            val head = HomeAtlasGeometry.orbitPoint(orbit, t, w, h)
            val twinkle = 0.72f + 0.28f * sin(now * 6.2f + meteor.phase * 40f)
            val glowRadius = 17f * meteor.scale * twinkle
            drawCircle(
                Brush.radialGradient(
                    0f to Color.White.copy(alpha = 0.95f),
                    0.25f to Color(0xFF7DBEFF).copy(alpha = 0.85f),
                    1f to trailColor.copy(alpha = 0f),
                    center = head,
                    radius = glowRadius,
                ),
                radius = glowRadius,
                center = head,
            )
            drawCircle(FlinkColors.Brand, radius = 3.1f * meteor.scale, center = head)
            drawCircle(Color.White, radius = 1.3f * meteor.scale, center = head)
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawWaves(
    w: Float,
    h: Float,
    now: Float,
) {
    for (layer in HomeAtlasGeometry.waveLayers) {
        val path = Path()
        var x = 0f
        while (x <= w) {
            val y = HomeAtlasGeometry.waveY(layer, x, w, h, now)
            if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
            x += 6f
        }
        drawPath(path, layer.line, style = Stroke(width = 1.2f))
        path.lineTo(w, h)
        path.lineTo(0f, h)
        path.close()
        drawPath(
            path,
            Brush.verticalGradient(
                listOf(layer.fill, Color(0xFFDBF0FF).copy(alpha = 0.10f)),
                startY = h * (layer.base - 0.05f),
                endY = h,
            ),
        )
    }
}

/**
 * Pure geometry for the home atlas background, split out so unit
 * tests can pin the sampling, orbit and wave maths without a
 * canvas. All constants mirror the approved HTML concept
 * (flinkvpn-atlas-canvas-20261221/index.html) one-to-one.
 */
object HomeAtlasGeometry {

    data class GeoDot(val lon: Float, val lat: Float)

    data class Meteor(val phase: Float, val scale: Float)

    data class Orbit(
        val cx: Float,
        val cy: Float,
        val rx: Float,
        val ry: Float,
        val rot: Float,
        val speed: Float,
        val meteors: List<Meteor>,
    )

    data class WaveLayer(
        val base: Float,
        val amp: Float,
        val len: Float,
        val speed: Float,
        val fill: Color,
        val line: Color,
    )

    /** Simplified continent outlines (lon, lat); dot sampling only. */
    val landPolygons: List<List<Pair<Float, Float>>> = listOf(
        listOf(-168f to 66f, -145f to 70f, -128f to 70f, -112f to 68f, -96f to 69f, -86f to 66f, -81f to 63f, -79f to 58f, -66f to 50f, -56f to 47f, -65f to 44f, -70f to 42f, -74f to 39f, -76f to 35f, -80f to 32f, -81f to 26f, -84f to 30f, -89f to 30f, -94f to 29f, -97f to 26f, -97f to 22f, -94f to 18f, -90f to 21f, -87f to 21f, -88f to 16f, -83f to 9f, -79f to 9f, -84f to 15f, -91f to 14f, -96f to 16f, -103f to 19f, -106f to 22f, -110f to 24f, -114f to 29f, -117f to 33f, -122f to 37f, -124f to 43f, -124f to 48f, -131f to 55f, -141f to 60f, -154f to 60f, -164f to 60f),
        listOf(-58f to 64f, -44f to 60f, -32f to 68f, -22f to 70f, -28f to 78f, -48f to 80f, -60f to 76f, -62f to 69f),
        listOf(-79f to 9f, -72f to 12f, -62f to 10f, -51f to 4f, -44f to -3f, -35f to -8f, -39f to -15f, -40f to -22f, -48f to -27f, -54f to -34f, -58f to -39f, -63f to -42f, -66f to -48f, -68f to -54f, -72f to -52f, -74f to -44f, -73f to -36f, -71f to -28f, -70f to -19f, -75f to -15f, -79f to -8f, -81f to -3f, -80f to 3f),
        listOf(-10f to 37f, -9f to 43f, -2f to 44f, -5f to 48f, 0f to 50f, 5f to 53f, 8f to 55f, 8f to 57f, 12f to 56f, 18f to 56f, 21f to 59f, 24f to 59f, 28f to 60f, 30f to 63f, 25f to 66f, 18f to 69f, 10f to 65f, 5f to 61f, 5f to 58f, 0f to 52f, -2f to 50f, -1f to 46f, 3f to 43f, 7f to 44f, 10f to 44f, 12f to 46f, 14f to 45f, 19f to 42f, 23f to 40f, 23f to 36f, 26f to 38f, 28f to 41f, 23f to 41f, 19f to 45f, 15f to 44f, 10f to 44f, 3f to 42f, 0f to 39f, -2f to 37f),
        listOf(-5f to 50f, -3f to 53f, -5f to 55f, -3f to 58f, -1f to 57f, 0f to 53f, 1f to 51f),
        listOf(-6f to 35f, 0f to 36f, 10f to 37f, 11f to 34f, 20f to 32f, 30f to 31f, 33f to 28f, 35f to 24f, 38f to 21f, 40f to 16f, 43f to 12f, 48f to 11f, 51f to 12f, 50f to 16f, 46f to 5f, 42f to -2f, 40f to -9f, 38f to -17f, 35f to -23f, 32f to -28f, 27f to -34f, 20f to -35f, 17f to -32f, 15f to -27f, 12f to -18f, 13f to -11f, 9f to -2f, 9f to 4f, 4f to 6f, -3f to 5f, -8f to 5f, -13f to 8f, -17f to 15f, -17f to 21f, -15f to 26f, -10f to 31f),
        listOf(28f to 41f, 36f to 42f, 42f to 44f, 48f to 46f, 52f to 50f, 55f to 52f, 60f to 55f, 68f to 57f, 75f to 60f, 85f to 63f, 95f to 66f, 105f to 68f, 115f to 70f, 128f to 71f, 140f to 72f, 153f to 70f, 163f to 69f, 173f to 66f, 178f to 65f, 170f to 60f, 162f to 58f, 157f to 52f, 150f to 50f, 142f to 50f, 141f to 45f, 138f to 40f, 135f to 35f, 129f to 33f, 126f to 38f, 122f to 38f, 120f to 32f, 122f to 28f, 116f to 23f, 109f to 19f, 107f to 12f, 104f to 8f, 101f to 6f, 99f to 9f, 98f to 14f, 95f to 16f, 92f to 21f, 89f to 22f, 86f to 20f, 81f to 14f, 77f to 8f, 73f to 16f, 69f to 22f, 66f to 25f, 60f to 25f, 56f to 27f, 51f to 29f, 49f to 30f, 48f to 26f, 52f to 24f, 56f to 24f, 59f to 22f, 55f to 17f, 49f to 13f, 44f to 12f, 43f to 16f, 40f to 20f, 37f to 24f, 35f to 29f, 34f to 31f, 36f to 36f, 30f to 36f),
        listOf(130f to 31f, 133f to 34f, 137f to 35f, 140f to 36f, 141f to 40f, 142f to 44f, 140f to 45f, 139f to 40f, 136f to 35f, 132f to 33f),
        listOf(95f to 5f, 102f to 0f, 108f to -3f, 114f to -4f, 120f to -5f, 126f to -4f, 132f to -4f, 138f to -5f, 144f to -6f, 148f to -9f, 142f to -8f, 134f to -8f, 126f to -9f, 118f to -9f, 110f to -8f, 102f to -4f, 96f to 1f),
        listOf(113f to -22f, 114f to -28f, 115f to -34f, 119f to -35f, 124f to -33f, 130f to -32f, 134f to -33f, 136f to -35f, 139f to -37f, 144f to -38f, 148f to -38f, 150f to -37f, 153f to -31f, 153f to -26f, 151f to -22f, 149f to -19f, 146f to -15f, 143f to -11f, 142f to -15f, 140f to -18f, 136f to -15f, 136f to -12f, 133f to -11f, 129f to -14f, 125f to -16f, 121f to -18f, 117f to -20f),
        listOf(167f to -45f, 170f to -43f, 173f to -40f, 176f to -38f, 178f to -37f, 175f to -37f, 172f to -41f, 169f to -44f),
    )

    /** Land dots pre-sampled on a 2.1 degree grid, computed once. */
    val dots: List<GeoDot> by lazy {
        val out = ArrayList<GeoDot>()
        var lat = 76f
        while (lat >= -56f) {
            var lon = -180f
            while (lon <= 180f) {
                if (landPolygons.any { inPolygon(lon, lat, it) }) out += GeoDot(lon, lat)
                lon += 2.1f
            }
            lat -= 2.1f
        }
        out
    }

    /** Three tilted orbits, five meteors, mixed directions. */
    val orbits: List<Orbit> = listOf(
        Orbit(0.52f, 0.46f, 0.55f, 0.21f, -0.20f, 0.055f,
            listOf(Meteor(0.12f, 1f), Meteor(0.58f, 0.8f))),
        Orbit(0.50f, 0.48f, 0.49f, 0.17f, -0.30f, -0.042f,
            listOf(Meteor(0.78f, 0.9f), Meteor(0.33f, 0.7f))),
        Orbit(0.54f, 0.44f, 0.59f, 0.26f, -0.13f, 0.032f,
            listOf(Meteor(0.92f, 0.65f))),
    )

    val waveLayers: List<WaveLayer> = listOf(
        WaveLayer(0.875f, 13f, 0.9f, 0.10f,
            Color(0xFFBAE0FD).copy(alpha = 0.34f), Color(0xFF7DBEFF).copy(alpha = 0.50f)),
        WaveLayer(0.915f, 16f, 0.65f, -0.07f,
            Color(0xFF93CDFD).copy(alpha = 0.30f), Color(0xFF60AAFA).copy(alpha = 0.55f)),
        WaveLayer(0.95f, 12f, 0.5f, 0.05f,
            Color(0xFF60AFFA).copy(alpha = 0.26f), Color(0xFF3B96F6).copy(alpha = 0.60f)),
    )

    fun inPolygon(lon: Float, lat: Float, polygon: List<Pair<Float, Float>>): Boolean {
        var inside = false
        var j = polygon.lastIndex
        for (i in polygon.indices) {
            val (xi, yi) = polygon[i]
            val (xj, yj) = polygon[j]
            if ((yi > lat) != (yj > lat) &&
                lon < (xj - xi) * (lat - yi) / (yj - yi) + xi
            ) {
                inside = !inside
            }
            j = i
        }
        return inside
    }

    /** Point on a tilted elliptical orbit; [t] in turns (0..1). */
    fun orbitPoint(orbit: Orbit, t: Float, w: Float, h: Float): Offset {
        val a = t * (PI * 2).toFloat()
        val x = cos(a) * orbit.rx * w
        val y = sin(a) * orbit.ry * h
        val c = cos(orbit.rot)
        val s = sin(orbit.rot)
        return Offset(orbit.cx * w + x * c - y * s, orbit.cy * h + x * s + y * c)
    }

    /** Meteor head position in turns at [nowSeconds], wrapped 0..1. */
    fun meteorPhase(meteor: Meteor, orbit: Orbit, nowSeconds: Float): Float {
        val raw = meteor.phase + nowSeconds * orbit.speed
        return ((raw % 1f) + 1f) % 1f
    }

    fun waveY(layer: WaveLayer, x: Float, w: Float, h: Float, nowSeconds: Float): Float {
        val twoPi = (PI * 2).toFloat()
        return h * layer.base +
            sin(x / w * twoPi * layer.len + nowSeconds * layer.speed * twoPi) * layer.amp +
            sin(x / w * (PI * 5.3).toFloat() - nowSeconds * layer.speed * 4.1f) * layer.amp * 0.28f
    }
}

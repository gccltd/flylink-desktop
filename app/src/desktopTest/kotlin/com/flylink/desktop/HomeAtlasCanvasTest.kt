package com.flylink.desktop

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the home atlas background geometry to the approved HTML
 * concept (flinkvpn-atlas-canvas-20261221): 11 continent polygons
 * sampled on a 2.1 degree grid, three tilted orbits with five
 * meteors running in both directions, three bottom wave layers.
 * The render shots prove it draws; these prove the maths the
 * animation clock drives actually moves the meteors.
 */
class HomeAtlasCanvasTest {

    @Test
    fun dotMapSamplesElevenContinents() {
        assertEquals(11, HomeAtlasGeometry.landPolygons.size)
        val dots = HomeAtlasGeometry.dots
        // Concept sampling yields ~2988 dots; float accumulation in
        // the grid walk may shift edge points by a few either way.
        assertTrue(dots.size in 2900..3100, "dot count ${dots.size}")
        assertTrue(dots.all { it.lon in -180f..180f && it.lat in -56f..76f })
        // Cached: the same list instance every frame, no resampling.
        assertTrue(dots === HomeAtlasGeometry.dots)
    }

    @Test
    fun landAndOceanPointsClassify() {
        fun land(lon: Float, lat: Float) =
            HomeAtlasGeometry.landPolygons.any { HomeAtlasGeometry.inPolygon(lon, lat, it) }
        assertTrue(land(116f, 40f)) // East Asia
        assertTrue(land(-100f, 40f)) // North America
        assertTrue(land(135f, -25f)) // Australia
        assertTrue(land(20f, 5f)) // Africa
        assertFalse(land(0f, -20f)) // South Atlantic
        assertFalse(land(-40f, -60f)) // Southern Ocean
    }

    @Test
    fun orbitsCarryFiveMeteorsInBothDirections() {
        val orbits = HomeAtlasGeometry.orbits
        assertEquals(3, orbits.size)
        assertEquals(5, orbits.sumOf { it.meteors.size })
        assertTrue(orbits.any { it.speed > 0f })
        assertTrue(orbits.any { it.speed < 0f })
    }

    @Test
    fun orbitPointRotatesAroundCentre() {
        val orbit = HomeAtlasGeometry.orbits[0]
        val w = 920f
        val h = 704f
        val start = HomeAtlasGeometry.orbitPoint(orbit, 0f, w, h)
        val quarter = HomeAtlasGeometry.orbitPoint(orbit, 0.25f, w, h)
        val full = HomeAtlasGeometry.orbitPoint(orbit, 1f, w, h)
        assertTrue(abs(start.x - full.x) < 0.01f && abs(start.y - full.y) < 0.01f)
        assertTrue(abs(start.x - quarter.x) > 100f, "quarter turn must move the point")
        // t=0 sits on the rotated +x axis from the orbit centre.
        assertTrue(start.x > orbit.cx * w)
    }

    @Test
    fun meteorPhaseAdvancesAndWraps() {
        val forward = HomeAtlasGeometry.orbits[0]
        val backward = HomeAtlasGeometry.orbits[1]
        val m = forward.meteors[0]
        val at0 = HomeAtlasGeometry.meteorPhase(m, forward, 0f)
        val at2 = HomeAtlasGeometry.meteorPhase(m, forward, 2f)
        assertTrue(at2 > at0, "forward meteor must advance")
        val b = backward.meteors[0]
        val b0 = HomeAtlasGeometry.meteorPhase(b, backward, 0f)
        val b2 = HomeAtlasGeometry.meteorPhase(b, backward, 2f)
        assertTrue(b2 < b0, "backward meteor must retreat")
        // Long-running clock stays wrapped into 0..1.
        for (now in listOf(60f, 3600f, 86400f)) {
            val phase = HomeAtlasGeometry.meteorPhase(m, forward, now)
            assertTrue(phase in 0f..1f, "phase $phase at ${now}s")
        }
    }

    @Test
    fun wavesStayInBottomBandAndMove() {
        val w = 920f
        val h = 704f
        for (layer in HomeAtlasGeometry.waveLayers) {
            var x = 0f
            while (x <= w) {
                val y = HomeAtlasGeometry.waveY(layer, x, w, h, 0f)
                assertTrue(y in h * 0.80f..h, "wave y $y outside bottom band")
                x += 23f
            }
        }
        val layer = HomeAtlasGeometry.waveLayers[0]
        val moved = (0..20).any { i ->
            val x = i * w / 20f
            abs(
                HomeAtlasGeometry.waveY(layer, x, w, h, 0f) -
                    HomeAtlasGeometry.waveY(layer, x, w, h, 3f),
            ) > 1f
        }
        assertTrue(moved, "wave must flow over time")
    }
}

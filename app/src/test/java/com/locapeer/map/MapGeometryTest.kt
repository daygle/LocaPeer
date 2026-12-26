package com.locapeer.map

import com.locapeer.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class MapGeometryTest {
    @Test fun `circle points all lie on the requested radius and the ring is closed`() {
        val ring = MapGeometry.circle(-33.87, 151.21, 500.0)
        assertEquals(65, ring.size)
        assertEquals(ring.first(), ring.last())
        ring.forEach { (lat, lng) ->
            assertEquals(500.0, GeoMath.haversineMetres(-33.87, 151.21, lat, lng), 1.0)
        }
    }

    @Test fun `circle rejects a segment count that cannot form a ring`() {
        for (segments in listOf(-1, 0, 1, 2)) {
            val failed = try {
                MapGeometry.circle(0.0, 0.0, 100.0, segments = segments)
                false
            } catch (e: IllegalArgumentException) {
                true
            }
            assertTrue("segments=$segments must be rejected", failed)
        }
        assertEquals(4, MapGeometry.circle(0.0, 0.0, 100.0, segments = 3).size)
    }

    @Test fun `circle crossing the antimeridian keeps longitudes in range`() {
        MapGeometry.circle(0.0, 179.999, 5_000.0).forEach { (_, lng) -> assertTrue(lng in -180.0..180.0) }
    }

    @Test fun `legacy osmdroid zoom maps one level lower and back`() {
        assertEquals(15.0, MapGeometry.fromLegacyZoom(16.0), 0.0)
        assertEquals(16.0, MapGeometry.toLegacyZoom(MapGeometry.fromLegacyZoom(16.0)), 0.0)
    }

    @Test fun `metres per dp halves with each zoom level`() {
        val z10 = MapGeometry.metresPerDp(0.0, 10.0)
        assertEquals(z10 / 2, MapGeometry.metresPerDp(0.0, 11.0), 1e-9)
        // At zoom 0 the 512 dp world spans the equator.
        assertEquals(40_075_016.686 / 512, MapGeometry.metresPerDp(0.0, 0.0), 1e-6)
    }

    @Test fun `pin palette index is valid for every signed hash including Int MIN`() {
        assertTrue(pinColorIndex(Int.MIN_VALUE) in 0 until 12)
        assertTrue(pinColorIndex(Int.MAX_VALUE) in 0 until 12)
        assertEquals(8, pinColorIndex(Int.MIN_VALUE))
        // Matches the pre-existing abs(hash) % size mapping, so default colours don't change.
        assertEquals(1, pinColorIndex(-1))
        assertEquals(1, pinColorIndex(13))
    }

    @Test fun `scale bar picks the largest 1-2-5 distance that fits`() {
        assertEquals(500.0, MapGeometry.niceScaleMetres(730.0), 0.0)
        assertEquals(2_000.0, MapGeometry.niceScaleMetres(4_999.0), 0.0)
        assertEquals(1.0, MapGeometry.niceScaleMetres(1.9), 0.0)
        assertEquals(0.0, MapGeometry.niceScaleMetres(0.0), 0.0)
    }

    @Test fun `scale bar labels use the chosen unit and roll up at a kilometre or mile`() {
        assertEquals(200.0 to "200 m", MapGeometry.scaleBar(350.0, imperial = false))
        assertEquals(2_000.0 to "2 km", MapGeometry.scaleBar(3_100.0, imperial = false))
        val (feetMetres, feetLabel) = MapGeometry.scaleBar(100.0, imperial = true)
        assertEquals("200 ft", feetLabel)
        assertEquals(200 / 3.28084, feetMetres, 1e-9)
        assertEquals("1 mi", MapGeometry.scaleBar(2_000.0, imperial = true).second)
    }

    @Test
    fun `an arrow keeps its place on the pin and points along the street, however the map lies`() {
        for (heading in listOf(0.0, 45.0, 130.0, 270.0)) for (bearing in listOf(0.0, 60.0, 200.0)) for (tilt in listOf(0.0, 50.0)) {
            val arrow = MapGeometry.arrowOnScreen(heading, bearing, tilt, offsetY = -30.0)
            // The map turns the offset by the icon's rotation: always straight up in the end.
            val turn = Math.toRadians(arrow.rotation)
            assertEquals(0.0, arrow.offsetX * cos(turn) - arrow.offsetY * sin(turn), 1e-9)
            assertEquals(-30.0, arrow.offsetX * sin(turn) + arrow.offsetY * cos(turn), 1e-9)
        }
        assertEquals(30.0, MapGeometry.arrowOnScreen(90.0, 60.0, 0.0, -30.0).rotation, 1e-9)
        // Leaning back squashes the way up the screen, so a diagonal street lies flatter.
        assertEquals(60.0, MapGeometry.arrowOnScreen(45.0, 0.0, Math.toDegrees(acos(1 / sqrt(3.0))), -30.0).rotation, 1e-9)
    }
}

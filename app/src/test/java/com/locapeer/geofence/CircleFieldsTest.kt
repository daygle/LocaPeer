package com.locapeer.geofence

import com.locapeer.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Test

/** Switching the area editor from a circle to a polygon. */
class CircleFieldsTest {
    private val triangle = listOf(0.0 to 0.0, 0.0 to 0.01, 0.01 to 0.0)
    private val left = CircleFields("0.003333", "0.003333", "443")

    @Test
    fun `looking at the circle and back keeps the drawn ring`() =
        assertEquals(triangle, ringForCircle(triangle, left, left.copy(), 443))

    @Test
    fun `an edited circle replaces the old ring`() {
        val ring = ringForCircle(triangle, left, CircleFields("10.0", "20.0", "1000"), 1000)
        assertEquals(24, ring.size)
        val (lat, lng) = GeoMath.ringCentroid(ring)
        assertEquals(10.0, lat, 0.0001)
        assertEquals(20.0, lng, 0.0001)
        assertEquals(1000.0, GeoMath.ringEffectiveRadiusMetres(ring), 5.0)
    }

    @Test
    fun `a new radius alone is an edit`() =
        assertEquals(24, ringForCircle(triangle, left, left.copy(radius = "900"), 900).size)

    @Test
    fun `a circle saved as such gets its first ring`() =
        assertEquals(24, ringForCircle(emptyList(), null, left, 443).size)

    @Test
    fun `without a usable centre nothing changes`() {
        assertEquals(triangle, ringForCircle(triangle, left, left.copy(lat = ""), 443))
        assertEquals(triangle, ringForCircle(triangle, left, left.copy(lat = "95"), 443))
        assertEquals(emptyList<Pair<Double, Double>>(), ringForCircle(emptyList(), null, CircleFields("", "", "500"), 500))
    }
}

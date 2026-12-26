package com.locapeer.geofence

import org.junit.Assert.assertEquals
import org.junit.Test

class AreaShapeTest {

    private val square = "0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0"

    @Test
    fun `distance from a circle is measured from its edge`() {
        val circle = AreaShape(lat = 0.0, lng = 0.0, radiusMetres = 500, polygon = null)

        assertEquals(0.0, circle.metresOutside(0.0, 0.0), 0.0)
        assertEquals(0.0, circle.metresOutside(0.004, 0.0), 0.0)
        // 0.01 degrees of latitude is ~1112 m.
        assertEquals(612.0, circle.metresOutside(0.01, 0.0), 2.0)
        assertEquals(500.0, circle.sizeMetres, 0.0)
    }

    @Test
    fun `distance from a polygon is measured from its nearest edge`() {
        val polygon = AreaShape(lat = 0.005, lng = 0.005, radiusMetres = 786, polygon = square)

        assertEquals(0.0, polygon.metresOutside(0.005, 0.005), 0.0)
        assertEquals(1112.0, polygon.metresOutside(0.02, 0.005), 3.0)
        // The radius of a circle with the same area, not the bounding radius.
        assertEquals(628.0, polygon.sizeMetres, 3.0)
    }

    @Test
    fun `an unusable ring falls back to the circle`() {
        val shape = AreaShape(lat = 0.0, lng = 0.0, radiusMetres = 500, polygon = "junk")

        assertEquals(0.0, shape.metresOutside(0.004, 0.0), 0.0)
        assertEquals(500.0, shape.sizeMetres, 0.0)
    }

    @Test
    fun `a stored radius is rounded and kept within the limits`() {
        assertEquals(786, areaRadiusMetres(785.6))
        assertEquals(MIN_AREA_RADIUS_M, areaRadiusMetres(3.0))
        assertEquals(MAX_AREA_RADIUS_M, areaRadiusMetres(1e9))
    }

    @Test
    fun `an untouched coordinate field keeps the exact stored value`() {
        val saved = 51.501234567
        assertEquals(saved, coordinateToSave(typed = 51.501235, text = "51.501235", saved = saved), 0.0)
        assertEquals(51.6, coordinateToSave(typed = 51.6, text = "51.6", saved = saved), 0.0)
        assertEquals(51.6, coordinateToSave(typed = 51.6, text = "51.6", saved = null), 0.0)
    }
}

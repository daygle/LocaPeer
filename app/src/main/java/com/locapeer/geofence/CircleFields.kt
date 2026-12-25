package com.locapeer.geofence

import com.locapeer.map.MapGeometry
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** The area editor's circle fields, as typed. */
internal data class CircleFields(val lat: String, val lng: String, val radius: String)

private const val RING_SEGMENTS = 24

/**
 * The ring to draw when the editor switches from a circle to a polygon.
 *
 * [ring] itself while the circle still is what it was when the user left that ring ([leftRingAs]),
 * so looking at the circle and back changes nothing. Once the circle was edited, or when there is no
 * ring yet, a new one is made from it: the old ring would silently undo the edit. The 24-gon is
 * scaled so its area matches the circle's: an inscribed polygon is slightly smaller than the circle
 * it approximates. A circle without a usable centre leaves [ring] alone.
 */
internal fun ringForCircle(
    ring: List<Pair<Double, Double>>,
    leftRingAs: CircleFields?,
    circle: CircleFields,
    radiusMetres: Int
): List<Pair<Double, Double>> {
    if (ring.isNotEmpty() && circle == leftRingAs) return ring
    val lat = circle.lat.toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return ring
    val lng = circle.lng.toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return ring
    val areaPreservingFactor = sqrt(2 * PI / (RING_SEGMENTS * sin(2 * PI / RING_SEGMENTS)))
    // MapGeometry.circle repeats its first point to close the ring; the editor keeps
    // rings open, with the closing edge implicit, so drop that duplicate.
    return MapGeometry.circle(lat, lng, radiusMetres * areaPreservingFactor, segments = RING_SEGMENTS).dropLast(1)
}

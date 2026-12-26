package com.locapeer.geofence

import com.locapeer.util.GeoMath
import com.locapeer.util.GeofencePolygon
import kotlin.math.roundToInt

/** Smallest and largest radius an area may have, in the editor, imports and restored backups alike. */
internal const val MIN_AREA_RADIUS_M = 50
internal const val MAX_AREA_RADIUS_M = 50_000

/** The radius to store for a circle of [metres], or for a polygon that far across from its centroid. */
internal fun areaRadiusMetres(metres: Double): Int =
    metres.roundToInt().coerceIn(MIN_AREA_RADIUS_M, MAX_AREA_RADIUS_M)

/**
 * Where an area is and how far away from it a position lies, for circles and polygons alike. Two
 * equal shapes are the same place, so an edit that changes one starts the inside/outside state afresh.
 */
internal data class AreaShape(
    val lat: Double,
    val lng: Double,
    val radiusMetres: Int,
    val polygon: String?
) {
    /** Null for a circle. A malformed ring falls back to the circle fields, not to an area nobody can enter. */
    private val ring: List<Pair<Double, Double>>? by lazy { GeofencePolygon.decode(polygon) }

    /**
     * Size used to judge whether a fix is sharp enough to mean "inside". A polygon's bounding
     * radius badly overstates a long, thin area, so it is the radius of a circle with the same area.
     */
    val sizeMetres: Double by lazy {
        ring?.let { GeoMath.ringEffectiveRadiusMetres(it).coerceAtLeast(1.0) } ?: radiusMetres.toDouble()
    }

    /** Metres from the position to the area's edge, or 0 inside it. */
    fun metresOutside(lat: Double, lng: Double): Double {
        val ring = ring
            ?: return (GeoMath.haversineMetres(lat, lng, this.lat, this.lng) - radiusMetres).coerceAtLeast(0.0)
        return if (GeoMath.pointInRing(lat, lng, ring)) 0.0 else GeoMath.distanceToRingMetres(lat, lng, ring)
    }
}

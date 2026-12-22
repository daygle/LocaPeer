package com.locapeer.geofence

import com.locapeer.data.dao.AnnouncedArea
import com.locapeer.util.GeoMath
import com.locapeer.util.GeofencePolygon

/** One position of this device. [elapsedMs] is monotonic; [atMs] is the same moment in UTC. */
internal data class OwnFix(
    val lat: Double,
    val lng: Double,
    val accuracy: Float,
    val elapsedMs: Long,
    val atMs: Long
)

/** This device entered or left an area. [atMs] is when it was first seen on the new side. */
internal data class AreaCrossing(val geofenceId: String, val entered: Boolean, val atMs: Long)

/**
 * Decides from this device's own fixes when it has arrived at or left an area. Other people are
 * told the outcome, so it prefers a late or missing report to a false one:
 *
 * - A fix only counts when it clearly puts the device on one side. A coarse fix, or one just past
 *   the edge, changes nothing.
 * - A crossing needs a second agreeing fix at least [CONFIRM_AFTER_MS] later, so driving past an
 *   area is not an arrival.
 * - The first fix after a start, [reset] or a change to the area's shape only records which side
 *   the device is on.
 *
 * Not thread safe; [ArrivalAnnouncer] holds a lock around it.
 */
internal class OwnAreaTracker {
    private class State(val geometry: String, val area: AnnouncedArea) {
        val ring: List<Pair<Double, Double>>? = GeofencePolygon.decode(area.polygon)
        /** Size used to judge whether a fix is sharp enough to mean "inside". */
        val sizeMetres: Double =
            ring?.let { GeoMath.ringEffectiveRadiusMetres(it) } ?: area.radiusMetres.toDouble()
        var inside: Boolean? = null
        /** The first fix that disagreed with [inside], waiting for a second one. */
        var candidate: OwnFix? = null
    }

    private val states = HashMap<String, State>()
    private var lastElapsedMs = Long.MIN_VALUE

    /** The areas to watch. State survives a rename, but not a move or a new shape. */
    fun setAreas(areas: List<AnnouncedArea>) {
        val byId = areas.associateBy { it.geofenceId }
        states.keys.retainAll(byId.keys)
        byId.forEach { (id, area) ->
            val geometry = "${area.lat},${area.lng},${area.radiusMetres},${area.polygon.orEmpty()}"
            if (states[id]?.geometry != geometry) states[id] = State(geometry, area)
        }
    }

    /** Forgets where the device is, after a gap in which it could have moved unseen. */
    fun reset() {
        states.values.forEach {
            it.inside = null
            it.candidate = null
        }
    }

    fun onFix(fix: OwnFix): List<AreaCrossing> {
        if (fix.elapsedMs <= lastElapsedMs) return emptyList()
        lastElapsedMs = fix.elapsedMs
        return states.mapNotNull { (id, state) ->
            val inside = side(state, fix) ?: return@mapNotNull null
            val candidate = state.candidate
            when {
                state.inside == null -> state.inside = inside
                state.inside == inside -> state.candidate = null
                candidate == null -> state.candidate = fix
                fix.elapsedMs - candidate.elapsedMs >= CONFIRM_AFTER_MS -> {
                    state.inside = inside
                    state.candidate = null
                    return@mapNotNull AreaCrossing(id, inside, candidate.atMs)
                }
            }
            null
        }
    }

    /** True inside, false outside, null when the fix cannot tell. */
    private fun side(state: State, fix: OwnFix): Boolean? {
        val ring = state.ring
        val metresOutside = if (ring != null) {
            if (GeoMath.pointInRing(fix.lat, fix.lng, ring)) 0.0
            else GeoMath.distanceToRingMetres(fix.lat, fix.lng, ring)
        } else {
            val area = state.area
            (GeoMath.haversineMetres(fix.lat, fix.lng, area.lat, area.lng) - area.radiusMetres).coerceAtLeast(0.0)
        }
        return when {
            metresOutside > maxOf(EXIT_BUFFER_M, fix.accuracy.toDouble()) -> false
            metresOutside == 0.0 && fix.accuracy <= maxOf(state.sizeMetres, ENTER_ACCURACY_FLOOR_M) -> true
            else -> null
        }
    }

    companion object {
        const val CONFIRM_AFTER_MS = 30_000L
        private const val EXIT_BUFFER_M = 50.0
        private const val ENTER_ACCURACY_FLOOR_M = 100.0
    }
}

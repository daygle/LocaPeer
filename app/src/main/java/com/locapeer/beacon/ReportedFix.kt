package com.locapeer.beacon

import android.location.Location

/**
 * The position that heartbeats carry. One value, so a heartbeat never mixes the position of one fix
 * with the age, provider or speed of another.
 */
internal data class ReportedFix(
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val accuracy: Float = 0f,
    val speed: Float = 0f,
    val bearing: Float = 0f,
    val altitude: Double = 0.0,
    /** UTC capture time (0 = unknown). */
    val capturedAtMs: Long = 0L,
    /** "gps", "network", ...; empty when unknown. */
    val provider: String = "",
    /**
     * Monotonic capture time (Location.elapsedRealtimeNanos, 0 = unknown). Fix age is measured on
     * this clock: the wall clock can be set hours off by the user, which would make every fresh fix
     * look stale and silently stop sharing.
     */
    val elapsedNanos: Long = 0L,
) {
    val hasPosition: Boolean get() = lat != 0.0 || lng != 0.0

    /** The next fix of the live stream, with the speed worked out for it. */
    fun followedBy(loc: Location, speedMps: Float?): ReportedFix = movedTo(loc).copy(
        speed = speedMps ?: 0f,
        bearing = if (loc.hasBearing()) loc.bearing else 0f,
        // GPS altitude is often missing (indoors, cold fix); keep the last known
        // reading rather than flicker to a misleading 0 m / sea level.
        altitude = if (loc.hasAltitude()) loc.altitude else altitude,
    )

    /** A one-shot fix from outside the stream. What it doesn't say stays as it was. */
    fun replacedBy(loc: Location): ReportedFix = movedTo(loc).copy(
        speed = if (loc.hasSpeed()) loc.speed else speed,
        bearing = if (loc.hasBearing()) loc.bearing else bearing,
        altitude = if (loc.hasAltitude()) loc.altitude else altitude,
    )

    /** Only the position, and when and how it was measured. */
    fun movedTo(loc: Location): ReportedFix = copy(
        lat = loc.latitude,
        lng = loc.longitude,
        accuracy = loc.accuracy,
        capturedAtMs = loc.time,
        provider = loc.provider ?: "",
        elapsedNanos = loc.elapsedRealtimeNanos,
    )
}

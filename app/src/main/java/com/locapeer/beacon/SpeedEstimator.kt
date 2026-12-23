package com.locapeer.beacon

import android.location.Location

/**
 * The speed of each accepted fix. Low-power (network) fixes often carry none, so it falls back to
 * displacement over time; without this a stationary device that starts driving could never leave
 * the STATIONARY state.
 */
internal class SpeedEstimator {
    private var prevFixLat = 0.0
    private var prevFixLng = 0.0
    private var prevFixElapsedNs = 0L
    private var prevFixAccuracy = 0f

    /** Null when the fix has no speed and there is no usable previous fix. */
    fun estimate(loc: Location, moving: Boolean): Float? {
        val derived = if (prevFixElapsedNs > 0L) {
            val dtSec = (loc.elapsedRealtimeNanos - prevFixElapsedNs) / 1_000_000_000f
            // Cap the window at 240s: past that the previous fix is likely a doze gap or
            // a LocationFilter stale-accept (its threshold is 5 min), and dividing a large
            // displacement over such a gap would fabricate a one-off high speed.
            if (dtSec in 1f..240f) {
                val dist = FloatArray(1)
                Location.distanceBetween(
                    prevFixLat, prevFixLng, loc.latitude, loc.longitude, dist,
                )
                // Once moving, cap the accuracy subtraction so a coarse fix can't zero out
                // real speed and demote the state; while stationary/unknown keep the fully
                // conservative reading that rejects parked drift.
                val subtractCap = if (moving) {
                    MotionMath.MOVING_ACCURACY_SUBTRACT_CAP_M
                } else {
                    Float.MAX_VALUE
                }
                MotionMath.derivedSpeedMps(dist[0], dtSec, prevFixAccuracy + loc.accuracy, subtractCap)
            } else null
        } else null
        prevFixLat = loc.latitude
        prevFixLng = loc.longitude
        prevFixElapsedNs = loc.elapsedRealtimeNanos
        prevFixAccuracy = loc.accuracy
        return if (loc.hasSpeed()) loc.speed else derived
    }
}

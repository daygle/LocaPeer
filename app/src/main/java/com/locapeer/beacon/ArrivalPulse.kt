package com.locapeer.beacon

/**
 * Whether a motion-state change is an arrival worth reporting immediately.
 *
 * Peers evaluate geofences only when a heartbeat arrives (the watcher's
 * `GeofenceEngine.evaluate` runs from the heartbeat pipeline), so a device that settles
 * after travelling would otherwise stay silent until its next cadence pulse - up to the
 * stationary interval (15 minutes by default) - before an ENTER alert could fire. A
 * confirmed moving -> STATIONARY transition is the moment the reported fix is known to be
 * at the destination, so it is worth one out-of-cadence heartbeat.
 *
 * Only the transition itself qualifies. Repeated STATIONARY samples, a first fix latching
 * STATIONARY from UNKNOWN, and departures all return false, so an already-settled device
 * adds no extra heartbeats.
 */
internal object ArrivalPulse {

    fun shouldPulse(previous: MotionState, current: MotionState): Boolean =
        current == MotionState.STATIONARY && previous.isMoving()

    /** Smallest distance between two fixes that still counts as one stop. */
    const val SAME_STOP_MIN_M = 50.0
    /**
     * Largest such distance, however coarse the fixes. Geofences can be street-sized, so an
     * earlier AR arrival (a red light, a slow queue) further back than this is a different
     * place, and the GPS settle at the real destination must report itself.
     */
    const val SAME_STOP_MAX_M = 100.0

    /**
     * Whether the GPS settle position is the stop the AR fast path already reported, so its
     * pulse would only repeat it. The fixes' combined accuracy widens the match, within
     * [SAME_STOP_MIN_M]..[SAME_STOP_MAX_M].
     */
    fun isSameStop(distanceM: Double, reportedAccuracyM: Float, settleAccuracyM: Float): Boolean {
        val tolerance = (reportedAccuracyM.toDouble() + settleAccuracyM.toDouble())
            .takeIf { it.isFinite() } ?: SAME_STOP_MAX_M
        return distanceM.isFinite() &&
            distanceM <= tolerance.coerceIn(SAME_STOP_MIN_M, SAME_STOP_MAX_M)
    }
}

/** The position an arrival heartbeat shared (see [ArrivalPulse.isSameStop]). */
internal data class ReportedStop(val lat: Double, val lng: Double, val accuracyM: Float)

/**
 * Fast arrival path driven by Activity Recognition.
 *
 * A confirmed moving -> STATIONARY GPS transition needs 4 consecutive still fixes
 * (~1.5-2 minutes at the driving poll) before [ArrivalPulse] can pulse, which is too late
 * for a geofence ENTER alert. Activity Recognition reports a STILL transition from its own
 * motion sensors instead, so this turns that reading into a one-shot request for a fresh
 * fix and accepts the arrival only when the fix corroborates rest.
 *
 * It is deliberately narrow about what counts:
 *  - only a STILL transition from a moving AR state opens a request;
 *  - a returning moving AR reading cancels it (a red light resuming, a brief slow patch);
 *  - the fresh fix must report at most [MotionMath.STATIONARY_MAX_MPS], and the GPS
 *    classifier must not have settled on its own (that path already pulses);
 *  - a repeated STILL re-entry, or a second fix for the same candidate, never pulses.
 */
internal class ArArrivalPulse {

    private var awaitingFix = false

    /**
     * A new Activity Recognition reading. Returns true when a fresh fix should be fetched
     * for this arrival candidate; false for re-entries and for a device already settled by
     * the GPS classifier.
     */
    fun onArTransition(
        previous: MotionState?,
        current: MotionState,
        gpsState: MotionState,
    ): Boolean {
        if (current.isMoving()) {
            awaitingFix = false
            return false
        }
        if (current != MotionState.STATIONARY) return false
        // Only a genuine transition from motion is an arrival. A repeated STILL event for
        // an already-still device must not fetch or pulse again.
        if (previous?.isMoving() != true) return false
        // The slow GPS path owns a device that is already settled. Pulsing from AR here
        // would duplicate the heartbeat it just sent for the same stop.
        if (gpsState == MotionState.STATIONARY) return false
        awaitingFix = true
        return true
    }

    /**
     * The fresh fix requested above has landed. Returns whether the arrival pulse should
     * be sent: the candidate must still be open, AR must still report STILL, the GPS
     * classifier must not have settled meanwhile, and the fix itself must be at rest.
     * A missing/non-finite speed cannot corroborate rest, so it fails closed.
     */
    fun onFreshFix(
        speedMps: Float?,
        arState: MotionState?,
        gpsState: MotionState,
    ): Boolean {
        if (!awaitingFix) return false
        awaitingFix = false
        if (arState != MotionState.STATIONARY) return false
        if (gpsState == MotionState.STATIONARY) return false
        val speed = speedMps ?: return false
        return speed.isFinite() && speed <= MotionMath.STATIONARY_MAX_MPS
    }

    /** The fix could not be obtained (timeout, failure or missing permission). */
    fun onFixUnavailable() {
        awaitingFix = false
    }

    /** Drop any in-flight candidate, e.g. when a stationary exit is confirmed. */
    fun cancel() {
        awaitingFix = false
    }
}

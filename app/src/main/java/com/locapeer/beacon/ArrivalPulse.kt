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

    /**
     * Whether a device that GPS never saw moving is at another place than the one last shared. Only
     * a distance that both fixes' errors together can't explain counts, so a coarse fix taken in the
     * same place never does.
     */
    fun hasMoved(distanceM: Double, sharedAccuracyM: Float, fixAccuracyM: Float): Boolean =
        distanceM > maxOf(SAME_STOP_MIN_M, sharedAccuracyM.toDouble() + fixAccuracyM.toDouble())
}

/** A position that a heartbeat shared (see [ArrivalPulse.isSameStop]). */
internal data class ReportedStop(val lat: Double, val lng: Double, val accuracyM: Float)

/**
 * Whether an arrival is worth sending again. It goes out at once, often on a coarse fix, and only
 * then does GPS sharpen the position. A coarse fix can be too vague for a contact's geofence, or lie
 * just outside it, and the sharper one would otherwise wait for the next stationary heartbeat
 * (15 minutes by default).
 */
internal class ArrivalFollowUp {
    private var accuracyM = 0f
    private var shared = false
    private var atMs: Long? = null

    /** An arrival heartbeat was attempted; [shared] is false if the fix was too coarse to send. */
    fun onArrival(accuracyM: Float, shared: Boolean, nowMs: Long) {
        this.accuracyM = accuracyM
        this.shared = shared
        atMs = nowMs
    }

    /**
     * Whether a new fix improves on the arrival. Each one sent becomes the arrival to improve on, so
     * having to halve the error keeps their number small.
     */
    fun improvesOn(accuracyM: Float, shareable: Boolean, nowMs: Long): Boolean {
        val arrivedAt = atMs ?: return false
        if (nowMs - arrivedAt > WINDOW_MS) {
            atMs = null
            return false
        }
        if (!shareable) return false
        return !shared || (this.accuracyM > SHARP_ENOUGH_M && accuracyM <= this.accuracyM / 2)
    }

    /** The device is moving again. */
    fun cancel() {
        atMs = null
    }

    private companion object {
        const val WINDOW_MS = 5 * 60_000L
        /** A fix this accurate can already be placed in any area worth an alert. */
        const val SHARP_ENOUGH_M = 25f
    }
}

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
 *  - the fresh fix must not report more than [MotionMath.STATIONARY_MAX_MPS];
 *  - if the GPS classifier has settled, that path has pulsed already, unless GPS never noticed
 *    the trip at all (a short walk from the parked car): then the fix must be at another place
 *    than the one last shared;
 *  - a repeated STILL re-entry, or a second fix for the same candidate, never pulses.
 */
internal class ArArrivalPulse {

    private var awaitingFix = false

    /**
     * A new Activity Recognition reading. Returns true when a fresh fix should be fetched
     * for this arrival candidate; false for re-entries.
     */
    fun onArTransition(previous: MotionState?, current: MotionState): Boolean {
        if (current.isMoving()) {
            awaitingFix = false
            return false
        }
        if (current != MotionState.STATIONARY) return false
        // Only a genuine transition from motion is an arrival. A repeated STILL event for
        // an already-still device must not fetch or pulse again.
        if (previous?.isMoving() != true) return false
        awaitingFix = true
        return true
    }

    /**
     * The fresh fix requested above has landed. Returns whether the arrival pulse should
     * be sent: the candidate must still be open, AR must still report STILL, and the fix must
     * not be in motion. Fixes indoors often carry no speed; the motion sensors' STILL is enough
     * then, and at worst a stop at a red light sends one heartbeat with a correct position.
     * [movedSinceShared]: the fix is at another place than the last heartbeat (see
     * [ArrivalPulse.hasMoved]), which a device that GPS already considers settled must be.
     */
    fun onFreshFix(
        speedMps: Float?,
        arState: MotionState?,
        gpsState: MotionState,
        movedSinceShared: Boolean,
    ): Boolean {
        if (!awaitingFix) return false
        awaitingFix = false
        if (arState != MotionState.STATIONARY) return false
        if (gpsState == MotionState.STATIONARY && !movedSinceShared) return false
        return speedMps == null || speedMps <= MotionMath.STATIONARY_MAX_MPS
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

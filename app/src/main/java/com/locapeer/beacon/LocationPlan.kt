package com.locapeer.beacon

import com.google.android.gms.location.Priority

/** What decides how hard GPS works right now. */
internal data class LocationConditions(
    val isSos: Boolean,
    val lowBattery: Boolean,
    /** The system Battery Saver is on. */
    val batterySaver: Boolean,
    /** A contact is watching live. */
    val liveView: Boolean,
    /** Confirming a departure, or recovering a stalled location stream. */
    val boosting: Boolean,
    /** Sharpening the position of a place the device has just settled at. */
    val anchorBoosting: Boolean,
    val cadenceState: MotionState,
    val arConfirmsStill: Boolean,
    val arConfirmsDriving: Boolean,
    val arFeedLive: Boolean,
    val stationaryForMs: Long,
    val cadenceIntervalMs: Long,
    val liveIntervalMs: Long,
)

internal data class LocationPlan(
    val priority: Int,
    val pollMs: Long,
    val maxDelayMs: Long,
    /** When the stationary poll is due to relax a step, so the plan must be made again; null if never. */
    val relaxInMs: Long?,
)

internal fun locationPlan(conditions: LocationConditions): LocationPlan = with(conditions) {
    val powerSaving = batterySaver && !isSos
    val accuratePriority = accurateFixPriority(batterySaver, lowBattery, isSos)
    val priority = when {
        isSos -> accuratePriority
        lowBattery -> Priority.PRIORITY_LOW_POWER
        liveView -> accuratePriority
        boosting -> accuratePriority
        anchorBoosting -> accuratePriority
        cadenceState == MotionState.DRIVING -> accuratePriority
        cadenceState == MotionState.STATIONARY -> Priority.PRIORITY_LOW_POWER
        else -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
    }
    val pollMs = when {
        isSos -> 10_000L
        lowBattery -> lowBatteryPollMs(cadenceIntervalMs)
        liveView -> liveIntervalMs
        // Sample fast during either boost so a usable fix actually lands inside the
        // window; both must precede the stationary branch, which otherwise waits
        // up to 2 minutes - the classification boost can now be live WHILE stationary, when
        // an exit candidate is pending its corroborating fix.
        anchorBoosting -> 15_000L
        boosting -> 15_000L
        // 30s for stationary: these are low-power (network-grade) fixes, so the
        // cost is small, and the poll interval is the floor under how fast a
        // departure from a settled place can even be *detected* - the exit
        // candidate needs a fix past the anchor threshold before it can be
        // corroborated (see StationaryExitDetector). At the previous 5-minute
        // poll a drive could be 5-10 minutes old before anyone was told.
        // When AR independently confirms the device is still, it covers departure
        // detection and the poll relaxes to a backstop (see STATIONARY_AR_STILL_POLL_MS).
        // Without AR the poll relaxes over a long stay (see stationaryPollMs).
        cadenceState == MotionState.STATIONARY ->
            stationaryPollMs(arConfirmsStill, powerSaving, stationaryForMs)
        cadenceState == MotionState.DRIVING ->
            drivingPollMs(cadenceIntervalMs, arConfirmsDriving)
        else -> movingPollMs(cadenceState, arFeedLive)
    }
    val maxDelayMs = when {
        isSos || liveView || boosting || anchorBoosting -> 0L
        // The poll is already long; batching on top would leave the fix a pulse
        // carries up to two polls old.
        lowBattery -> pollMs
        // No extra batching on top of the relaxed AR-still poll, so a GPS-only
        // departure (AR missed the transition) is still seen within one poll.
        cadenceState == MotionState.STATIONARY && (arConfirmsStill || powerSaving) -> pollMs
        // Batch the fast early polls, but never past the backstop poll, so a GPS-only
        // departure is still seen within two minutes however long the stay.
        cadenceState == MotionState.STATIONARY ->
            (pollMs * 2).coerceAtMost(STATIONARY_AR_STILL_POLL_MS)
        else -> pollMs
    }
    val gpsOnlyStay = cadenceState == MotionState.STATIONARY && !arConfirmsStill && !powerSaving &&
        !isSos && !lowBattery && !liveView && !boosting && !anchorBoosting
    val relaxInMs = if (gpsOnlyStay) nextStationaryPollStepMs(stationaryForMs)?.minus(stationaryForMs) else null
    LocationPlan(priority, pollMs, maxDelayMs, relaxInMs)
}

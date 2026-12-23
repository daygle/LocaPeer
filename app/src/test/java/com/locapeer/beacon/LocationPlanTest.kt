package com.locapeer.beacon

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Test

/** How hard GPS works, and which condition wins when several apply. */
class LocationPlanTest {
    private val min = 60_000L

    /** Settled a moment ago, with only GPS to notice a departure. */
    private val still = LocationConditions(
        isSos = false,
        lowBattery = false,
        batterySaver = false,
        liveView = false,
        boosting = false,
        anchorBoosting = false,
        cadenceState = MotionState.STATIONARY,
        arConfirmsStill = false,
        arConfirmsDriving = false,
        arFeedLive = false,
        stationaryForMs = 0L,
        cadenceIntervalMs = 15 * min,
        liveIntervalMs = 5_000L,
    )

    private fun check(conditions: LocationConditions, priority: Int, pollMs: Long, maxDelayMs: Long, relaxInMs: Long? = null) =
        assertEquals(LocationPlan(priority, pollMs, maxDelayMs, relaxInMs), locationPlan(conditions))

    @Test fun `an SOS beats a low battery, Battery Saver and a contact watching`() =
        check(
            still.copy(isSos = true, lowBattery = true, batterySaver = true, liveView = true),
            Priority.PRIORITY_HIGH_ACCURACY, 10_000L, 0L,
        )

    @Test fun `a low battery stays frugal while driving`() =
        check(
            still.copy(lowBattery = true, cadenceState = MotionState.DRIVING, cadenceIntervalMs = 30 * min),
            Priority.PRIORITY_LOW_POWER, 10 * min, 10 * min,
        )

    @Test fun `a contact watching gets the live interval at once`() =
        check(still.copy(liveView = true, boosting = true), Priority.PRIORITY_HIGH_ACCURACY, 5_000L, 0L)

    @Test fun `both boosts sample fast while the device is still`() {
        check(still.copy(boosting = true), Priority.PRIORITY_HIGH_ACCURACY, 15_000L, 0L)
        check(still.copy(anchorBoosting = true), Priority.PRIORITY_HIGH_ACCURACY, 15_000L, 0L)
    }

    @Test fun `Battery Saver avoids the most accurate mode outside an SOS`() =
        check(
            still.copy(batterySaver = true, cadenceState = MotionState.DRIVING, cadenceIntervalMs = min),
            Priority.PRIORITY_BALANCED_POWER_ACCURACY, 30_000L, 30_000L,
        )

    @Test fun `moving follows the motion state`() {
        check(
            still.copy(cadenceState = MotionState.DRIVING, cadenceIntervalMs = 4 * min, arFeedLive = true, arConfirmsDriving = true),
            Priority.PRIORITY_HIGH_ACCURACY, min, min,
        )
        check(
            still.copy(cadenceState = MotionState.WALKING, arFeedLive = true),
            Priority.PRIORITY_BALANCED_POWER_ACCURACY, min, min,
        )
    }

    @Test fun `a stay seen only by GPS relaxes in steps`() {
        check(still.copy(stationaryForMs = 4 * min), Priority.PRIORITY_LOW_POWER, 30_000L, min, relaxInMs = 6 * min)
        check(still.copy(stationaryForMs = 12 * min), Priority.PRIORITY_LOW_POWER, min, 2 * min, relaxInMs = 18 * min)
        check(still.copy(stationaryForMs = 40 * min), Priority.PRIORITY_LOW_POWER, 2 * min, 2 * min)
    }

    @Test fun `a stay confirmed by the motion sensors starts at the slowest poll`() =
        check(still.copy(arFeedLive = true, arConfirmsStill = true), Priority.PRIORITY_LOW_POWER, 2 * min, 2 * min)
}

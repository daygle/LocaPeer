package com.locapeer.beacon

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArArrivalPulseTest {
    @Test
    fun `transition token accepts fill-in results on both sides of Android 12`() {
        val update = android.app.PendingIntent.FLAG_UPDATE_CURRENT
        assertEquals(update, activityTransitionFlags(30))
        assertEquals(update or android.app.PendingIntent.FLAG_MUTABLE, activityTransitionFlags(31))
    }

    @Test
    fun `arrival fixes respect Battery Saver except during SOS`() {
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, accurateFixPriority(batterySaver = true, lowBattery = false, isSos = false))
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, accurateFixPriority(batterySaver = false, lowBattery = false, isSos = false))
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, accurateFixPriority(batterySaver = true, lowBattery = false, isSos = true))
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, accurateFixPriority(batterySaver = false, lowBattery = false, isSos = true))
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, accurateFixPriority(batterySaver = false, lowBattery = true, isSos = false))
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, accurateFixPriority(batterySaver = false, lowBattery = true, isSos = true))
    }

    /** A detector with an open candidate: AR just reported STILL after driving. */
    private fun pending(): ArArrivalPulse = ArArrivalPulse().apply {
        assertTrue(
            onArTransition(
                previous = MotionState.DRIVING,
                current = MotionState.STATIONARY
            )
        )
    }

    @Test
    fun `still after motion requests a fresh fix and a resting fix completes the arrival`() {
        val pulse = ArArrivalPulse()
        assertTrue(
            pulse.onArTransition(MotionState.DRIVING, MotionState.STATIONARY)
        )
        assertTrue(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `walking to a stop is also a fast-path arrival`() {
        val pulse = ArArrivalPulse()
        assertTrue(
            pulse.onArTransition(MotionState.WALKING, MotionState.STATIONARY)
        )
        assertTrue(pulse.onFreshFix(0.2f, MotionState.STATIONARY, MotionState.WALKING, movedSinceShared = false))
    }

    @Test
    fun `a red light that resumes before the fix cancels the pulse`() {
        val pulse = pending()
        // The vehicle pulls away while the fresh fix is in flight.
        assertFalse(
            pulse.onArTransition(MotionState.STATIONARY, MotionState.DRIVING)
        )
        // The fix lands after the cancellation: no arrival heartbeat.
        assertFalse(pulse.onFreshFix(0f, MotionState.DRIVING, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `a fresh fix that still reports motion does not pulse`() {
        assertFalse(pending().onFreshFix(4f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `the fix must be at rest by the stationary speed threshold`() {
        assertTrue(
            pending().onFreshFix(
                MotionMath.STATIONARY_MAX_MPS,
                MotionState.STATIONARY,
                MotionState.DRIVING,
                movedSinceShared = false
            )
        )
        assertFalse(
            pending().onFreshFix(
                MotionMath.STATIONARY_MAX_MPS + 0.01f,
                MotionState.STATIONARY,
                MotionState.DRIVING,
                movedSinceShared = false
            )
        )
    }

    @Test
    fun `a fix without a speed is taken as at rest while the sensors say still`() {
        assertTrue(pending().onFreshFix(null, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
        assertFalse(pending().onFreshFix(null, MotionState.DRIVING, MotionState.DRIVING, movedSinceShared = false))
        assertFalse(pending().onFreshFix(Float.NaN, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `a device that GPS considers settled pulses only from another place`() {
        // GPS settled on its own, and its transition pulsed for this stop.
        assertFalse(pending().onFreshFix(0f, MotionState.STATIONARY, MotionState.STATIONARY, movedSinceShared = false))
        // GPS never noticed the trip, so nothing has reported this stop.
        assertTrue(pending().onFreshFix(0f, MotionState.STATIONARY, MotionState.STATIONARY, movedSinceShared = true))
    }

    @Test
    fun `a repeated still event does not open a second request`() {
        val pulse = pending()
        assertFalse(
            pulse.onArTransition(MotionState.STATIONARY, MotionState.STATIONARY)
        )
        // The original candidate is still the open one.
        assertTrue(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `a stop is reported at most once`() {
        val pulse = pending()
        assertTrue(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `a first reading without a previous moving state does not open a request`() {
        val pulse = ArArrivalPulse()
        assertFalse(pulse.onArTransition(null, MotionState.STATIONARY))
        assertFalse(pulse.onArTransition(MotionState.UNKNOWN, MotionState.STATIONARY))
    }

    @Test
    fun `a failed fix gives up without pulsing`() {
        val pulse = pending()
        pulse.onFixUnavailable()
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }

    @Test
    fun `a cancelled candidate gives up without pulsing`() {
        val pulse = pending()
        pulse.cancel()
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING, movedSinceShared = false))
    }
}

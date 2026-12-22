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
                current = MotionState.STATIONARY,
                gpsState = MotionState.DRIVING
            )
        )
    }

    @Test
    fun `still after motion requests a fresh fix and a resting fix completes the arrival`() {
        val pulse = ArArrivalPulse()
        assertTrue(
            pulse.onArTransition(MotionState.DRIVING, MotionState.STATIONARY, MotionState.DRIVING)
        )
        assertTrue(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `walking to a stop is also a fast-path arrival`() {
        val pulse = ArArrivalPulse()
        assertTrue(
            pulse.onArTransition(MotionState.WALKING, MotionState.STATIONARY, MotionState.WALKING)
        )
        assertTrue(pulse.onFreshFix(0.2f, MotionState.STATIONARY, MotionState.WALKING))
    }

    @Test
    fun `a red light that resumes before the fix cancels the pulse`() {
        val pulse = pending()
        // The vehicle pulls away while the fresh fix is in flight.
        assertFalse(
            pulse.onArTransition(MotionState.STATIONARY, MotionState.DRIVING, MotionState.DRIVING)
        )
        // The fix lands after the cancellation: no arrival heartbeat.
        assertFalse(pulse.onFreshFix(0f, MotionState.DRIVING, MotionState.DRIVING))
    }

    @Test
    fun `a fresh fix that still reports motion does not pulse`() {
        assertFalse(pending().onFreshFix(4f, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `the fix must be at rest by the stationary speed threshold`() {
        assertTrue(
            pending().onFreshFix(
                MotionMath.STATIONARY_MAX_MPS,
                MotionState.STATIONARY,
                MotionState.DRIVING
            )
        )
        assertFalse(
            pending().onFreshFix(
                MotionMath.STATIONARY_MAX_MPS + 0.01f,
                MotionState.STATIONARY,
                MotionState.DRIVING
            )
        )
    }

    @Test
    fun `a missing speed cannot corroborate rest`() {
        assertFalse(pending().onFreshFix(null, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `an already settled device does not open a request`() {
        val pulse = ArArrivalPulse()
        // The GPS classifier already settled, and its own transition pulsed.
        assertFalse(
            pulse.onArTransition(MotionState.DRIVING, MotionState.STATIONARY, MotionState.STATIONARY)
        )
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.STATIONARY))
    }

    @Test
    fun `a repeated still event does not open a second request`() {
        val pulse = pending()
        assertFalse(
            pulse.onArTransition(MotionState.STATIONARY, MotionState.STATIONARY, MotionState.DRIVING)
        )
        // The original candidate is still the open one.
        assertTrue(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `a stop is reported at most once`() {
        val pulse = pending()
        assertTrue(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING))
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `a first reading without a previous moving state does not open a request`() {
        val pulse = ArArrivalPulse()
        assertFalse(pulse.onArTransition(null, MotionState.STATIONARY, MotionState.DRIVING))
        assertFalse(pulse.onArTransition(MotionState.UNKNOWN, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `a failed fix gives up without pulsing`() {
        val pulse = pending()
        pulse.onFixUnavailable()
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING))
    }

    @Test
    fun `a cancelled candidate gives up without pulsing`() {
        val pulse = pending()
        pulse.cancel()
        assertFalse(pulse.onFreshFix(0f, MotionState.STATIONARY, MotionState.DRIVING))
    }
}

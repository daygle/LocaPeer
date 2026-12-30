package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrivalPulseTest {

    @Test
    fun `settling from every moving state requests an immediate pulse`() {
        MotionState.entries.filter { it.isMoving() }.forEach { moving ->
            assertTrue(
                "$moving -> STATIONARY should pulse",
                ArrivalPulse.shouldPulse(moving, MotionState.STATIONARY)
            )
        }
    }

    @Test
    fun `a device that is already settled adds no pulse`() {
        assertFalse(ArrivalPulse.shouldPulse(MotionState.STATIONARY, MotionState.STATIONARY))
    }

    @Test
    fun `a first fix latching stationary from unknown adds no pulse`() {
        // Startup, or the first reading after an exit was confirmed: no evidence of travel
        // towards a destination, so the normal schedule (which already pulses immediately
        // when nothing has been sent yet) owns this case.
        assertFalse(ArrivalPulse.shouldPulse(MotionState.UNKNOWN, MotionState.STATIONARY))
    }

    @Test
    fun `leaving a place adds no pulse`() {
        assertFalse(ArrivalPulse.shouldPulse(MotionState.STATIONARY, MotionState.WALKING))
        assertFalse(ArrivalPulse.shouldPulse(MotionState.STATIONARY, MotionState.DRIVING))
        assertFalse(ArrivalPulse.shouldPulse(MotionState.STATIONARY, MotionState.UNKNOWN))
    }

    @Test
    fun `changing between moving states adds no pulse`() {
        assertFalse(ArrivalPulse.shouldPulse(MotionState.DRIVING, MotionState.WALKING))
        assertFalse(ArrivalPulse.shouldPulse(MotionState.WALKING, MotionState.RUNNING))
    }

    @Test
    fun `only a moving to stationary transition ever qualifies`() {
        MotionState.entries.forEach { previous ->
            MotionState.entries.forEach { current ->
                val expected = current == MotionState.STATIONARY && previous.isMoving()
                assertEquals(
                    "$previous -> $current",
                    expected,
                    ArrivalPulse.shouldPulse(previous, current)
                )
            }
        }
    }

    @Test
    fun `a GPS settle beside the AR-reported stop is the same stop`() {
        assertTrue(ArrivalPulse.isSameStop(distanceM = 20.0, reportedAccuracyM = 8f, settleAccuracyM = 10f))
        // Combined accuracy widens the match above the floor.
        assertTrue(ArrivalPulse.isSameStop(distanceM = 70.0, reportedAccuracyM = 40f, settleAccuracyM = 40f))
    }

    @Test
    fun `an AR arrival further back never suppresses the destination pulse`() {
        // A red light 400 m before home: the GPS settle at home must still pulse.
        assertFalse(ArrivalPulse.isSameStop(distanceM = 400.0, reportedAccuracyM = 10f, settleAccuracyM = 10f))
        // Coarse fixes cannot stretch the match past the ceiling.
        assertFalse(ArrivalPulse.isSameStop(distanceM = 150.0, reportedAccuracyM = 500f, settleAccuracyM = 500f))
        assertFalse(ArrivalPulse.isSameStop(distanceM = 60.0, reportedAccuracyM = 5f, settleAccuracyM = 5f))
    }

    @Test
    fun `non-finite inputs fail towards pulsing again`() {
        assertFalse(ArrivalPulse.isSameStop(Double.NaN, 10f, 10f))
        assertTrue(ArrivalPulse.isSameStop(30.0, Float.NaN, 10f))
        assertFalse(ArrivalPulse.isSameStop(150.0, Float.POSITIVE_INFINITY, 10f))
    }

    @Test
    fun `another place is one that the accuracy of the fixes cannot explain`() {
        assertFalse(ArrivalPulse.hasMoved(distanceM = 40.0, sharedAccuracyM = 5f, fixAccuracyM = 5f))
        assertTrue(ArrivalPulse.hasMoved(distanceM = 60.0, sharedAccuracyM = 5f, fixAccuracyM = 5f))
        assertFalse(ArrivalPulse.hasMoved(distanceM = 100.0, sharedAccuracyM = 10f, fixAccuracyM = 100f))
        assertTrue(ArrivalPulse.hasMoved(distanceM = 120.0, sharedAccuracyM = 10f, fixAccuracyM = 100f))
        assertFalse(ArrivalPulse.hasMoved(Double.NaN, 10f, 10f))
        assertFalse(ArrivalPulse.hasMoved(200.0, Float.NaN, 10f))
    }
}

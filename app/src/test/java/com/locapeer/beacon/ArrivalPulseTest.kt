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
}

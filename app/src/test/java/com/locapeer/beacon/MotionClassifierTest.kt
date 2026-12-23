package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MotionClassifierTest {
    private val motion = MotionClassifier()

    @Test fun `the first sample decides at once, also after leaving a place`() {
        assertEquals(MotionState.UNKNOWN, motion.sample(MotionState.STATIONARY))
        motion.reset()
        assertEquals(MotionState.UNKNOWN, motion.sample(MotionState.DRIVING))
        assertEquals(MotionState.DRIVING, motion.state)
    }

    @Test fun `a drive ends only after four still samples in a row`() {
        motion.sample(MotionState.DRIVING)
        repeat(3) { assertNull(motion.sample(MotionState.STATIONARY)) }
        // The red light turned green: the count starts over.
        assertNull(motion.sample(MotionState.DRIVING))
        repeat(3) { assertNull(motion.sample(MotionState.STATIONARY)) }
        assertEquals(MotionState.DRIVING, motion.sample(MotionState.STATIONARY))
        assertEquals(MotionState.STATIONARY, motion.state)
    }

    @Test fun `samples that disagree with each other don't add up`() {
        motion.sample(MotionState.WALKING)
        assertNull(motion.sample(MotionState.DRIVING))
        assertNull(motion.sample(MotionState.CYCLING))
        assertNull(motion.sample(MotionState.DRIVING))
        assertEquals(MotionState.WALKING, motion.sample(MotionState.DRIVING))
    }
}

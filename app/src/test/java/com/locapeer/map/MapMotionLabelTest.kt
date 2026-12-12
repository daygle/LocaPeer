package com.locapeer.map

import com.locapeer.R
import com.locapeer.util.motionLabelResource
import org.junit.Assert.assertEquals
import org.junit.Test

/** Covers the translated motion labels shared by the map and history report. */
class MapMotionLabelTest {

    @Test
    fun `every app motion state maps to its own translated label`() {
        assertEquals(R.string.motion_stationary, motionLabelResource("STATIONARY"))
        assertEquals(R.string.motion_walking, motionLabelResource("WALKING"))
        assertEquals(R.string.motion_running, motionLabelResource("RUNNING"))
        assertEquals(R.string.motion_cycling, motionLabelResource("CYCLING"))
        assertEquals(R.string.motion_driving, motionLabelResource("DRIVING"))
    }

    @Test
    fun `a state in any case maps to the same label`() {
        assertEquals(R.string.motion_driving, motionLabelResource("driving"))
        assertEquals(R.string.motion_walking, motionLabelResource("Walking"))
    }

    @Test
    fun `unknown, blank and foreign states fall back to the generic label`() {
        assertEquals(R.string.fallback_unknown, motionLabelResource("UNKNOWN"))
        assertEquals(R.string.fallback_unknown, motionLabelResource(""))
        assertEquals(R.string.fallback_unknown, motionLabelResource("FLYING"))
        assertEquals(R.string.fallback_unknown, motionLabelResource("DRIVING; drop table"))
    }
}

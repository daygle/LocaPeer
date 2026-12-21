package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackstopAlarmTest {
    private val min = 60_000L

    @Test
    fun `long pulse delays keep their own catch-up alarm`() {
        assertEquals(5 * min, backstopDelayMs(5 * min))
        assertEquals(15 * min, backstopDelayMs(15 * min))
        assertEquals(30 * min, backstopDelayMs(30 * min))
    }

    @Test
    fun `short pulse delays arm the watchdog no closer than 15 minutes`() {
        assertEquals(15 * min, backstopDelayMs(5_000L))
        assertEquals(15 * min, backstopDelayMs(2 * min))
        assertEquals(15 * min, backstopDelayMs(0L))
    }

    @Test
    fun `frequent pulses do not re-arm the alarm every time`() {
        val armed = 1_000_000L
        assertFalse(backstopNeedsRearm(armed, armed + 5_000L))
        assertFalse(backstopNeedsRearm(armed, armed + 60_000L))
        assertTrue(backstopNeedsRearm(armed, armed + 60_001L))
    }

    @Test
    fun `an alarm armed later than wanted, or none, is re-armed`() {
        assertTrue(backstopNeedsRearm(null, 1_000L))
        assertTrue(backstopNeedsRearm(2_000_000L, 1_000_000L))
    }
}

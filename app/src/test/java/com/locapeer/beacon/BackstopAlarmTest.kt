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

    @Test
    fun `an SOS is caught up within a minute and a running service keeps the alarm from firing`() {
        assertEquals(min, backstopDelayMs(15_000L, isSos = true))
        // Never earlier than the pulse it backs up.
        assertEquals(5 * min, backstopDelayMs(5 * min, isSos = true))
        // Pulses every 15 s: the alarm armed at 0 for 1:00 is moved out by the second pulse.
        assertFalse(backstopNeedsRearm(min, min + 15_000L, isSos = true))
        assertTrue(backstopNeedsRearm(min, min + 30_000L, isSos = true))
        // Starting an SOS pulls in the ordinary alarm, and ending it moves the alarm out again.
        assertTrue(backstopNeedsRearm(16 * min, min, isSos = true))
        assertTrue(backstopNeedsRearm(min, 16 * min))
    }
}

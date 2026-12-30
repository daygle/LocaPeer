package com.locapeer.beacon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PulseDueTest {
    private val now = 1_000_000L

    private fun isDue(delayMs: Long, afterMs: Long) =
        PulseDue().apply { scheduled(delayMs, now) }.isDue(now + afterMs)

    @Test
    fun `nothing is due before a pulse is scheduled`() {
        assertFalse(PulseDue().isDue(now))
    }

    @Test
    fun `a pulse is due once its delay has passed in real time`() {
        assertFalse(isDue(delayMs = 120_000L, afterMs = 60_000L))
        assertTrue(isDue(delayMs = 120_000L, afterMs = 120_000L))
        assertTrue(isDue(delayMs = 120_000L, afterMs = 900_000L))
        assertTrue(isDue(delayMs = 0L, afterMs = 0L))
    }

    @Test
    fun `a fix that lands a moment early does not leave the pulse to the next one`() {
        assertTrue(isDue(delayMs = 60_000L, afterMs = 58_000L))
        assertFalse(isDue(delayMs = 60_000L, afterMs = 57_999L))
        // Live pulses keep their pace.
        assertFalse(isDue(delayMs = 5_000L, afterMs = 4_000L))
        assertTrue(isDue(delayMs = 5_000L, afterMs = 4_500L))
    }

    @Test
    fun `the latest schedule counts`() {
        val due = PulseDue()
        due.scheduled(60_000L, now)
        due.scheduled(900_000L, now + 60_000L)
        assertFalse(due.isDue(now + 120_000L))
    }
}

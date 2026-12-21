package com.locapeer.beacon

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Test

class FirstFixMaxAgeTest {
    private val high = Priority.PRIORITY_HIGH_ACCURACY
    private val balanced = Priority.PRIORITY_BALANCED_POWER_ACCURACY
    private val low = Priority.PRIORITY_LOW_POWER

    @Test
    fun `starting the stream demands a fresh fix`() {
        assertEquals(0L, firstFixMaxAgeMs(high, 0L, low, 120_000L))
    }

    @Test
    fun `a relaxation may reuse a fix up to one old poll old`() {
        // Anchor boost ending: high accuracy every 15 s -> low power every 30 s.
        assertEquals(15_000L, firstFixMaxAgeMs(high, 15_000L, low, 30_000L))
        // Stationary poll slowing at the same priority.
        assertEquals(30_000L, firstFixMaxAgeMs(low, 30_000L, low, 60_000L))
    }

    @Test
    fun `raising accuracy or sampling faster demands a fresh fix`() {
        assertEquals(0L, firstFixMaxAgeMs(low, 120_000L, high, 120_000L))
        assertEquals(0L, firstFixMaxAgeMs(balanced, 60_000L, balanced, 30_000L))
        assertEquals(0L, firstFixMaxAgeMs(low, 30_000L, balanced, 60_000L))
    }
}

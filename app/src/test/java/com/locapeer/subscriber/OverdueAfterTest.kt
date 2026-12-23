package com.locapeer.subscriber

import org.junit.Assert.assertEquals
import org.junit.Test

/** When a silent contact counts as overdue, for the missed-update alert and the map pin. */
class OverdueAfterTest {

    @Test
    fun `short intervals wait four minutes`() {
        assertEquals(4 * 60_000L, overdueAfterMs(60, isSos = false))
        assertEquals(4 * 60_000L, overdueAfterMs(120, isSos = false))
        // An app that reports no interval.
        assertEquals(4 * 60_000L, overdueAfterMs(0, isSos = false))
    }

    @Test
    fun `longer intervals wait twice the interval`() {
        assertEquals(10 * 60_000L, overdueAfterMs(5 * 60, isSos = false))
        assertEquals(30 * 60_000L, overdueAfterMs(15 * 60, isSos = false))
    }

    @Test
    fun `an SOS is overdue after two minutes`() {
        assertEquals(2 * 60_000L, overdueAfterMs(15, isSos = true))
        assertEquals(10 * 60_000L, overdueAfterMs(5 * 60, isSos = true))
    }
}

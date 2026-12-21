package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StationaryPollTest {
    private val min = 60_000L

    @Test
    fun `without activity recognition the poll relaxes over a long stay`() {
        assertEquals(30_000L, stationaryPollMs(arConfirmsStill = false, powerSaving = false, stationaryForMs = 0L))
        assertEquals(30_000L, stationaryPollMs(false, false, 10 * min - 1))
        assertEquals(60_000L, stationaryPollMs(false, false, 10 * min))
        assertEquals(60_000L, stationaryPollMs(false, false, 30 * min - 1))
        assertEquals(120_000L, stationaryPollMs(false, false, 30 * min))
        assertEquals(120_000L, stationaryPollMs(false, false, 8 * 60 * min))
    }

    @Test
    fun `activity recognition stillness or battery saver use the backstop from the start`() {
        assertEquals(120_000L, stationaryPollMs(arConfirmsStill = true, powerSaving = false, stationaryForMs = 0L))
        assertEquals(120_000L, stationaryPollMs(arConfirmsStill = false, powerSaving = true, stationaryForMs = 0L))
    }

    @Test
    fun `the next relax step is scheduled until the poll is at its slowest`() {
        assertEquals(10 * min, nextStationaryPollStepMs(0L))
        assertEquals(30 * min, nextStationaryPollStepMs(10 * min))
        assertNull(nextStationaryPollStepMs(30 * min))
    }
}

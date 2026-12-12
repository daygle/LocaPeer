package com.locapeer.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The time filter's two pickers must never leave a window that matches nothing. Before, picking
 * a start later than the end (22:00 while the end still read 08:00) queried an empty range and
 * the screen claimed there were no recorded pings for a day that had plenty.
 */
class HistoryDayWindowTest {

    private val dayStart = 1_700_000_000_000L
    private val dayEnd = dayStart + DAY_MS // a 24 h day
    private val hour = 3_600_000L

    private fun bounds(start: Long, end: Long) =
        HistoryDayWindow.bounds(dayStart, dayEnd, start, end)

    @Test
    fun `a start picked after the end keeps a usable window`() {
        val (start, end) = HistoryDayWindow.withStart(22 * hour, 8 * hour)
        assertEquals(22 * hour, start)
        assertEquals(OPEN_END_OFFSET_MS, end)

        val (from, to) = bounds(start, end)
        assertEquals(dayStart + 22 * hour, from)
        assertEquals(dayEnd, to)
        assertTrue("the window must not be empty", from < to)
    }

    @Test
    fun `an end picked before the start moves the start to midnight`() {
        val (start, end) = HistoryDayWindow.withEnd(22 * hour, 8 * hour)
        assertEquals(0L, start)
        assertEquals(8 * hour, end)

        val (from, to) = bounds(start, end)
        assertEquals(dayStart, from)
        assertEquals(dayStart + 8 * hour + 1, to)
        assertTrue(from < to)
    }

    @Test
    fun `midnight as an end means the whole day`() {
        // An end of 00:00 reads as "until midnight", so the picked start is kept and the window
        // runs to the real end of the day.
        val (start, end) = HistoryDayWindow.withEnd(10 * hour, 0L)
        assertEquals(10 * hour, start)
        assertEquals(OPEN_END_OFFSET_MS, end)
        assertEquals(dayEnd, bounds(start, end).second)
    }

    @Test
    fun `picking a start equal to the end keeps data instead of hiding it`() {
        val (start, end) = HistoryDayWindow.withStart(9 * hour, 9 * hour)
        assertEquals(9 * hour, start)
        assertEquals(OPEN_END_OFFSET_MS, end)
        val (from, to) = bounds(start, end)
        assertTrue(from < to)
    }

    @Test
    fun `the open end covers a twenty-five hour day`() {
        // A fall-back day is 25 h: the default end must reach the real next midnight.
        val longDayEnd = dayStart + DAY_MS + hour
        val (from, to) = HistoryDayWindow.bounds(dayStart, longDayEnd, 0L, OPEN_END_OFFSET_MS)
        assertEquals(dayStart, from)
        assertEquals(longDayEnd, to)
    }

    @Test
    fun `a start outside the day is clamped into it`() {
        // A 23 h spring-forward day cannot hold 23:30, so the clamp keeps the window in range.
        val shortDayEnd = dayStart + DAY_MS - hour
        val (from, to) = HistoryDayWindow.bounds(dayStart, shortDayEnd, 23 * hour + 30 * 60_000, OPEN_END_OFFSET_MS)
        assertEquals(shortDayEnd, from)
        assertEquals(shortDayEnd, to)
    }

    @Test
    fun `every pick produces an ordered window`() {
        val picks = listOf(0L, 1 * hour, 8 * hour, 22 * hour, OPEN_END_OFFSET_MS)
        for (start in picks) {
            for (end in picks) {
                val (chosenStart, chosenEnd) = HistoryDayWindow.withStart(start, end)
                val (from, to) = bounds(chosenStart, chosenEnd)
                assertTrue("start=$start end=$end gave $from..$to", from <= to)
            }
        }
    }
}

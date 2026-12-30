package com.locapeer.history

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The time filter must never leave a window that matches nothing, and it must read the picked
 * times as clock times rather than elapsed time: on a 23 h spring-forward day, 23:30 is 22.5 h
 * after midnight, so adding 23.5 h would land past the next midnight and empty the window.
 */
class HistoryDayWindowTest {

    private val zone = ZoneId.of("Europe/Berlin")
    private val hour = 60

    private fun dayStart(date: LocalDate): Long =
        date.atStartOfDay(zone).toInstant().toEpochMilli()

    private fun dayEnd(date: LocalDate): Long =
        date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    // Berlin springs forward at 02:00 on 2026-03-29, so that day lasts 23 h.
    private val springStart = dayStart(LocalDate.of(2026, 3, 29))
    private val springEnd = dayEnd(LocalDate.of(2026, 3, 29))

    // Berlin falls back at 03:00 on 2026-10-25, so that day lasts 25 h.
    private val autumnStart = dayStart(LocalDate.of(2026, 10, 25))
    private val autumnEnd = dayEnd(LocalDate.of(2026, 10, 25))

    // A plain day, for the ordering rules.
    private val summerStart = dayStart(LocalDate.of(2026, 6, 15))
    private val summerEnd = dayEnd(LocalDate.of(2026, 6, 15))

    private fun bounds(
        startMinute: Int,
        endMinute: Int,
        start: Long = summerStart,
        end: Long = summerEnd,
    ) = HistoryDayWindow.bounds(start, end, startMinute, endMinute, zone)

    @Test
    fun `the test days really are twenty-three and twenty-five hours`() {
        assertEquals(23 * 3_600_000L, springEnd - springStart)
        assertEquals(25 * 3_600_000L, autumnEnd - autumnStart)
    }

    @Test
    fun `a late start on a spring-forward day still leaves a window`() {
        // 23:30 local exists on this day, 22.5 h after midnight. Elapsed-offset arithmetic put
        // it 23.5 h after midnight, past the next midnight, and the window came out empty.
        val (from, to) = bounds(23 * hour + 30, MINUTES_PER_DAY, springStart, springEnd)
        assertEquals(springStart + 22 * 3_600_000L + 30 * 60_000L, from)
        assertEquals(springEnd, to)
        assertTrue("the window must not be empty", from < to)
    }

    @Test
    fun `a window that starts in the spring-forward gap keeps a window`() {
        // 02:30 does not exist on this day. Java moved it forward to 03:30, which is later than
        // the picked end of 03:15, so the window came out empty.
        val (from, to) = bounds(2 * hour + 30, 3 * hour + 15, springStart, springEnd)
        assertEquals(springStart + 2 * 3_600_000L, from) // 01:00Z, where the gap ends
        assertEquals(springStart + 2 * 3_600_000L + 16 * 60_000L, to)
        assertTrue("the window must not be empty", from < to)
    }

    @Test
    fun `a window entirely inside the gap still covers the gap end`() {
        val (from, to) = bounds(2 * hour + 10, 2 * hour + 50, springStart, springEnd)
        assertEquals(springStart + 2 * 3_600_000L, from)
        assertEquals(from + 60_000L, to)
    }

    @Test
    fun `an early start on a fall-back day stays inside the day`() {
        val (from, to) = bounds(1 * hour, 4 * hour, autumnStart, autumnEnd)
        assertTrue(from >= autumnStart)
        assertTrue(to <= autumnEnd)
        assertTrue(from < to)
    }

    @Test
    fun `the whole day spans a fall-back day's twenty-five hours`() {
        val (from, to) = bounds(0, MINUTES_PER_DAY, autumnStart, autumnEnd)
        assertEquals(autumnStart, from)
        assertEquals(autumnEnd, to)
    }

    @Test
    fun `a start picked after the end keeps a usable window`() {
        val (start, end) = HistoryDayWindow.withStart(22 * hour, 8 * hour)
        assertEquals(22 * hour, start)
        assertEquals(MINUTES_PER_DAY, end)
        val (from, to) = bounds(start, end)
        assertTrue(from < to)
    }

    @Test
    fun `an end picked before the start moves the start to midnight`() {
        val (start, end) = HistoryDayWindow.withEnd(22 * hour, 8 * hour)
        assertEquals(0, start)
        assertEquals(8 * hour, end)
        val (from, to) = bounds(start, end)
        assertEquals(summerStart, from)
        assertEquals(summerStart + 8 * 3_600_000L + 60_000L, to)
    }

    @Test
    fun `the last minute picked is included whole`() {
        val (_, to) = bounds(8 * hour, 10 * hour)
        val tenOClock = summerStart + 10 * 3_600_000L
        assertTrue(tenOClock + 59_999L < to)
        assertEquals(tenOClock + 60_000L, to)
        assertEquals(summerEnd, bounds(0, MINUTES_PER_DAY - 1).second)
    }

    @Test
    fun `midnight as an end means the whole day`() {
        val (start, end) = HistoryDayWindow.withEnd(10 * hour, 0)
        assertEquals(10 * hour, start)
        assertEquals(MINUTES_PER_DAY, end)
        assertEquals(summerEnd, bounds(start, end).second)
    }

    @Test
    fun `picking a start equal to the end keeps data instead of hiding it`() {
        val (start, end) = HistoryDayWindow.withStart(9 * hour, 9 * hour)
        assertEquals(9 * hour, start)
        assertEquals(MINUTES_PER_DAY, end)
        val (from, to) = bounds(start, end)
        assertTrue(from < to)
    }

    @Test
    fun `every pick pair produces an ordered window`() {
        val picks = listOf(0, 1 * hour, 8 * hour, 22 * hour, MINUTES_PER_DAY - 1, MINUTES_PER_DAY)
        for (start in picks) {
            for (end in picks) {
                val (chosenStart, chosenEnd) = HistoryDayWindow.withStart(start, end)
                val (from, to) = bounds(chosenStart, chosenEnd)
                // Strictly ordered: a window that matches nothing is the bug under test.
                assertTrue("start=$start end=$end gave $from..$to", from < to)
            }
        }
    }
}

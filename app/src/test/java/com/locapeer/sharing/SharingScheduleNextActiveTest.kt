package com.locapeer.sharing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Validates [SharingSchedule.msUntilNextActive], which the heartbeat service uses
 * while suspended off-schedule to sleep until the window actually opens instead of
 * re-checking at the motion cadence all night. Day indexing is Monday = 0, matching
 * [SharingSchedule.isActive].
 */
class SharingScheduleNextActiveTest {

    private fun rule(days: Int, start: Int, end: Int) =
        newScheduleRule().copy(days = days, startMinute = start, endMinute = end)

    /** In UTC, where every day is 24 h. 2026-06-01 is a Monday. */
    private fun minutesUntilNextActive(rules: List<ScheduleRule>, dayIndex: Int, minute: Int): Int? {
        val now = LocalDate.of(2026, 6, 1 + dayIndex).atStartOfDay().plusMinutes(minute.toLong())
        return SharingSchedule.msUntilNextActive(rules, now.toInstant(ZoneOffset.UTC).toEpochMilli(), ZoneOffset.UTC)
            ?.let { (it / 60_000L).toInt() }
    }

    /** Where the window that [rule] opens after [from] starts, in Berlin's clock time. */
    private fun nextInBerlin(rule: ScheduleRule, from: LocalDateTime): LocalDateTime {
        val berlin = ZoneId.of("Europe/Berlin")
        val now = from.atZone(berlin).toInstant()
        val wait = SharingSchedule.msUntilNextActive(listOf(rule), now.toEpochMilli(), berlin)!!
        return LocalDateTime.ofInstant(now.plusMillis(wait), berlin)
    }

    private val everyDay = 0b1111111
    private val mondayOnly = 0b0000001

    @Test
    fun `empty rules mean always active so zero minutes`() {
        assertEquals(0, minutesUntilNextActive(emptyList(), 0, 600))
    }

    @Test
    fun `active right now returns zero`() {
        val rules = listOf(rule(everyDay, 540, 1020)) // 09:00-17:00
        assertEquals(0, minutesUntilNextActive(rules, 2, 600)) // Wed 10:00
    }

    @Test
    fun `window later the same day`() {
        val rules = listOf(rule(everyDay, 540, 1020)) // 09:00-17:00
        // Monday 07:30 -> opens at 09:00, 90 minutes away.
        assertEquals(90, minutesUntilNextActive(rules, 0, 450))
    }

    @Test
    fun `window crosses to the next day`() {
        val rules = listOf(rule(everyDay, 540, 1020)) // 09:00-17:00
        // Monday 18:00 (just past close) -> Tuesday 09:00: 6h to midnight + 9h = 900 min.
        assertEquals(900, minutesUntilNextActive(rules, 0, 1080))
    }

    @Test
    fun `overnight rule active before midnight and matching inside the wrap`() {
        val rules = listOf(rule(everyDay, 1320, 300)) // 22:00-05:00 wrapping
        // 23:00 is inside the wrapped window.
        assertEquals(0, minutesUntilNextActive(rules, 3, 1380))
        // 02:00 is inside the preceding day's wrapped tail.
        assertEquals(0, minutesUntilNextActive(rules, 3, 120))
        // 12:00 -> next open at 22:00 the same day: 600 minutes.
        assertEquals(600, minutesUntilNextActive(rules, 3, 720))
    }

    @Test
    fun `overnight rule uses the start day for its next-day tail`() {
        val rules = listOf(rule(mondayOnly, 1320, 300))
        assertFalse(SharingSchedule.isActive(rules, 0, 120)) // Monday 02:00
        assertTrue(SharingSchedule.isActive(rules, 0, 1320)) // Monday 22:00
        assertTrue(SharingSchedule.isActive(rules, 1, 300)) // Tuesday 05:00 inclusive
        assertFalse(SharingSchedule.isActive(rules, 1, 301))
        assertEquals(0, minutesUntilNextActive(rules, 1, 120))
        assertEquals(1200, minutesUntilNextActive(rules, 0, 120))
    }

    @Test
    fun `overnight rule wraps from Sunday into Monday`() {
        val rules = listOf(rule(0b1000000, 1320, 300))
        assertTrue(SharingSchedule.isActive(rules, 0, 120))
        assertFalse(SharingSchedule.isActive(rules, 6, 120))
    }

    @Test
    fun `wraps across the end of the week`() {
        val rules = listOf(rule(mondayOnly, 540, 1020)) // Monday 09:00-17:00 only
        // Sunday (index 6) 18:00 -> Monday 09:00: 6h to midnight + 9h = 900 min.
        assertEquals(900, minutesUntilNextActive(rules, 6, 1080))
        // Monday 18:00 -> the following Monday 09:00: 6h + 6 days + 9h.
        assertEquals(360 + 6 * 1440 + 540, minutesUntilNextActive(rules, 0, 1080))
    }

    @Test
    fun `rules that can never match return null`() {
        val rules = listOf(rule(0, 540, 1020)) // empty day mask
        assertNull(minutesUntilNextActive(rules, 0, 600))
    }

    @Test
    fun `a window still opens on time after a night the clocks change`() {
        val eightToFive = rule(everyDay, 480, 1020)
        val spring = LocalDateTime.of(2026, 3, 28, 22, 0)
        assertEquals(LocalDateTime.of(2026, 3, 29, 8, 0), nextInBerlin(eightToFive, spring))
        val autumn = LocalDateTime.of(2026, 10, 24, 22, 0)
        assertEquals(LocalDateTime.of(2026, 10, 25, 8, 0), nextInBerlin(eightToFive, autumn))
    }

    @Test
    fun `a window whose start the clocks skip opens when they go forward`() {
        val evening = LocalDateTime.of(2026, 3, 28, 22, 0)
        assertEquals(LocalDateTime.of(2026, 3, 29, 3, 0), nextInBerlin(rule(everyDay, 150, 360), evening))
        // Skipped whole: the next one is a day later.
        assertEquals(LocalDateTime.of(2026, 3, 30, 2, 10), nextInBerlin(rule(everyDay, 130, 170), evening))
    }

    @Test
    fun `the wait ends on the minute the window opens`() {
        val now = LocalDateTime.of(2026, 6, 1, 7, 59, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(30_000L, SharingSchedule.msUntilNextActive(listOf(rule(everyDay, 480, 1020)), now, ZoneOffset.UTC))
    }
}

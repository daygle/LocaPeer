package com.locapeer.sharing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/** A daily window that began [startedMinutesAgo] and is still running, also when it spans midnight. */
internal fun windowAroundNow(startedMinutesAgo: Int): ScheduleRule {
    val now = LocalTime.now().toSecondOfDay() / 60
    return ScheduleRule("w", startMinute = Math.floorMod(now - startedMinutesAgo, 1440), endMinute = (now + 30) % 1440)
}

class AlertScheduleStartTest {
    private val weekdays = 0b0011111

    /** In UTC. 2026-06-01 is a Monday. */
    private fun at(day: Int, hour: Int, minute: Int = 0) =
        LocalDateTime.of(2026, 6, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun start(nowMs: Long, vararg rules: ScheduleRule) = currentWindowStartMs(rules.toList(), nowMs, ZoneOffset.UTC)

    @Test
    fun `a window starts at its rule's start`() {
        val nineToFive = ScheduleRule("a", days = weekdays, startMinute = 540, endMinute = 1020)
        assertEquals(at(1, 9), start(at(1, 9), nineToFive))
        assertEquals(at(1, 9), start(at(1, 16, 59), nineToFive))
        assertNull(start(at(1, 8, 59), nineToFive))
        assertNull(start(at(1, 17, 1), nineToFive))
        assertNull(start(at(6, 12), nineToFive))
    }

    @Test
    fun `an overnight window started the day before`() {
        val night = ScheduleRule("a", days = 1, startMinute = 1320, endMinute = 360)
        assertEquals(at(1, 22), start(at(2, 5), night))
        assertNull(start(at(3, 5), night))
    }

    @Test
    fun `windows without a gap between them are one`() {
        val morning = ScheduleRule("a", startMinute = 480, endMinute = 719)
        val afternoon = ScheduleRule("b", startMinute = 720, endMinute = 1080)
        assertEquals(at(3, 8), start(at(3, 15), morning, afternoon))
        val weekdaysAllDay = ScheduleRule("c", days = weekdays)
        assertEquals(at(8, 0), start(at(11, 15), weekdaysAllDay))
    }

    @Test
    fun `an alert that is never off has no start`() {
        assertNull(start(at(3, 15)))
        assertNull(start(at(3, 15), ScheduleRule("a")))
    }

    @Test
    fun `a window starts at the local time when the clocks change that day`() {
        val zone = ZoneId.of("Europe/Berlin")
        val rule = ScheduleRule("a", startMinute = 540, endMinute = 1020)
        fun local(hour: Int) = LocalDateTime.of(2026, 3, 29, hour, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(local(9), currentWindowStartMs(listOf(rule), local(12), zone))
    }

    @Test
    fun `a start the clocks skip is the moment they go forward`() {
        val zone = ZoneId.of("Europe/Berlin")
        val rule = ScheduleRule("a", startMinute = 150, endMinute = 360) // 02:30-06:00
        val threeOClock = LocalDateTime.of(2026, 3, 29, 3, 0).atZone(zone).toInstant().toEpochMilli()
        for (minutes in listOf(0, 10, 120)) {
            assertEquals(threeOClock, currentWindowStartMs(listOf(rule), threeOClock + minutes * 60_000L, zone))
        }
    }

    @Test
    fun `only the first decided look after the start is due`() {
        val rules = listOf(windowAroundNow(startedMinutesAgo = 10))
        val now = System.currentTimeMillis()
        val starts = AlertScheduleStart()
        starts.watch("k", previousSentAtMs = now - 3_600_000L, nowMs = now)
        assertTrue(starts.isDue("k", rules, now))
        // A look that couldn't tell leaves it for the next one.
        starts.watch("k", previousSentAtMs = now, nowMs = now)
        assertTrue(starts.isDue("k", rules, now))
        starts.judged("k", now)
        assertFalse(starts.isDue("k", rules, now))
    }

    @Test
    fun `a contact never seen before is not due`() {
        val rules = listOf(windowAroundNow(startedMinutesAgo = 10))
        val now = System.currentTimeMillis()
        val starts = AlertScheduleStart()
        starts.watch("k", previousSentAtMs = null, nowMs = now)
        assertFalse(starts.isDue("k", rules, now))
    }
}

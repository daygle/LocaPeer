package com.locapeer.util

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "en-rUS")
class DayHeadingTest {
    private fun at(day: LocalDate, hour: Int) =
        day.atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val today = LocalDate.of(2026, 1, 1)

    @Test fun `recent days are named and older ones dated`() {
        val now = at(today, 9)
        assertEquals("Today", DisplayFormat.dayHeading(at(today, 1), now))
        assertEquals("Yesterday", DisplayFormat.dayHeading(at(today.minusDays(1), 23), now))
        assertTrue(DisplayFormat.dayHeading(at(today.minusDays(2), 12), now).contains("2025"))
        assertFalse(DisplayFormat.dayHeading(at(today, 12), at(today.plusDays(40), 9)).contains("2026"))
    }

    @Test fun `the day changes at midnight, not after a full day`() {
        assertTrue(DisplayFormat.isDifferentDay(at(today, 23), at(today.plusDays(1), 0)))
        assertFalse(DisplayFormat.isDifferentDay(at(today, 0), at(today, 23)))
    }
}

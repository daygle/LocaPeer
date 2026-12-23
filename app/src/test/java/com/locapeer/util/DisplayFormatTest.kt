package com.locapeer.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.Calendar
import java.util.SimpleTimeZone
import java.util.TimeZone

/**
 * Area display for polygon fences.
 *
 * The imperial branch used to roll up to square miles at 43,560 ft² - one acre, not one
 * square mile - so a normal fence (a 50 m radius is ~7,850 m²) rendered as "0.0 mi²". It
 * now switches at one square mile. The metric branch switches at one square kilometre.
 */
class DisplayFormatTest {

    private var previousLocale: Locale = Locale.getDefault()
    private var previousImperialDistance = false

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousImperialDistance = DisplayFormat.useImperialDistance
        // areaValue formats through DisplayFormat.locale(), which falls back to the JVM
        // default outside a running app. Pin it so the decimal separator is predictable.
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        DisplayFormat.useImperialDistance = previousImperialDistance
        Locale.setDefault(previousLocale)
    }

    @Test
    fun `imperial keeps square feet for a normal geofence`() {
        DisplayFormat.useImperialDistance = true
        // A 50 m radius fence: 7,854 m², about 84,500 ft². This is the regression case that
        // read "0.0 mi²" when the switch was at one acre.
        val area = DisplayFormat.areaValue(7_854.0)
        assertTrue("expected square feet, got \"$area\"", area.endsWith(" ft²"))
        assertFalse("must not roll up to square miles yet, got \"$area\"", area.contains("mi²"))
    }

    @Test
    fun `imperial keeps square feet up to one square mile`() {
        DisplayFormat.useImperialDistance = true
        // 2,000,000 m² is ~21.5 million ft²: still below one square mile (27,878,400 ft²).
        val area = DisplayFormat.areaValue(2_000_000.0)
        assertTrue("expected square feet, got \"$area\"", area.endsWith(" ft²"))
    }

    @Test
    fun `imperial switches at exactly one square mile`() {
        DisplayFormat.useImperialDistance = true
        assertEquals("1.0 mi²", DisplayFormat.areaValue(2_589_988.110336))
    }

    @Test
    fun `imperial uses square miles once past one square mile`() {
        DisplayFormat.useImperialDistance = true
        // 4,000,000 m² is ~43 million ft², about 1.5 mi².
        assertEquals("1.5 mi²", DisplayFormat.areaValue(4_000_000.0))
    }

    @Test
    fun `metric switches to square kilometres at one square kilometre`() {
        DisplayFormat.useImperialDistance = false
        assertEquals("1500 m²", DisplayFormat.areaValue(1_500.0))
        assertEquals("2.0 km²", DisplayFormat.areaValue(2_000_000.0))
    }

    @Test
    fun `a negative area reads as zero`() {
        DisplayFormat.useImperialDistance = false
        assertEquals("0 m²", DisplayFormat.areaValue(-5.0))
    }

    @Test
    fun `speed rounds to the nearest whole unit`() {
        val previousImperialSpeed = DisplayFormat.useImperialSpeed
        try {
            // 3.5 m/s is 12.6 km/h: truncation read it as "12 km/h", a step low.
            DisplayFormat.useImperialSpeed = false
            assertEquals("13 km/h", DisplayFormat.speedValue(3.5f))
            // 5.6 m/s is 12.5 mph, which used to read "12 mph".
            DisplayFormat.useImperialSpeed = true
            assertEquals("13 mph", DisplayFormat.speedValue(5.6f))
        } finally {
            DisplayFormat.useImperialSpeed = previousImperialSpeed
        }
    }

    @Test
    fun `a time of day skipped by today's clock change still reads as itself`() {
        val zone = TimeZone.getDefault()
        try {
            val today = Calendar.getInstance()
            // Clocks go forward from 02:00 to 03:00 today, so 02:30 does not exist locally.
            val end = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 30) }
            TimeZone.setDefault(
                SimpleTimeZone(
                    zone.rawOffset, "Test",
                    today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH), 0, 2 * 3_600_000,
                    end.get(Calendar.MONTH), end.get(Calendar.DAY_OF_MONTH), 0, 2 * 3_600_000
                )
            )
            assertEquals("02:30", DisplayFormat.clockMinute(150).padStart(5, '0').take(5))
            assertEquals(DisplayFormat.clockMinute(150), com.locapeer.sharing.SharingSchedule.formatTime(150))
        } finally {
            TimeZone.setDefault(zone)
        }
    }
}

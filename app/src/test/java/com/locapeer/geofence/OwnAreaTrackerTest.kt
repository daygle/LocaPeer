package com.locapeer.geofence

import com.locapeer.data.dao.AnnouncedArea
import com.locapeer.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When this device counts as having arrived at or left one of its own areas. */
class OwnAreaTrackerTest {
    private val home = AnnouncedArea("home", "Home", 0.0, 0.0, 150, null, "peer", "BOTH", "[]")
    private val tracker = OwnAreaTracker().apply { setAreas(listOf(home)) }

    /** A fix [metres] north of the area's centre, [sec] seconds in. */
    private fun fix(sec: Long, metres: Double, accuracy: Float = 10f) =
        OwnFix(GeoMath.offsetLatitude(0.0, metres), 0.0, accuracy, sec * 1000, sec * 1000)

    private fun feed(vararg fixes: OwnFix) = fixes.flatMap { tracker.onFix(it) }

    @Test
    fun `an arrival needs a second fix and carries the time of the first`() {
        assertEquals(
            listOf(AreaCrossing("home", entered = true, atMs = 60_000)),
            feed(fix(0, 2_000.0), fix(60, 100.0), fix(75, 50.0), fix(90, 20.0), fix(120, 0.0))
        )
    }

    @Test
    fun `passing by is not an arrival`() {
        assertTrue(feed(fix(0, 1_000.0), fix(30, 100.0), fix(45, -100.0), fix(60, -600.0), fix(120, -2_000.0)).isEmpty())
    }

    @Test
    fun `leaving is announced once`() {
        assertEquals(
            listOf(AreaCrossing("home", entered = false, atMs = 60_000)),
            feed(fix(0, 0.0), fix(60, 400.0), fix(100, 900.0), fix(200, 3_000.0))
        )
    }

    @Test
    fun `the first fix only records where the device is`() {
        assertTrue(feed(fix(0, 0.0), fix(60, 10.0), fix(120, 0.0)).isEmpty())
    }

    @Test
    fun `a coarse fix or one just past the edge decides nothing`() {
        // 400 m out but accurate to 500 m, then 40 m past the edge: neither proves a departure.
        assertTrue(feed(fix(0, 0.0), fix(60, 400.0, accuracy = 500f), fix(120, 190.0), fix(180, 190.0)).isEmpty())
        // Coarser than the area, so it cannot start an arrival either.
        val away = OwnAreaTracker().apply { setAreas(listOf(home)) }
        assertTrue(listOf(fix(0, 2_000.0), fix(60, 0.0, 400f), fix(120, 0.0, 400f)).flatMap { away.onFix(it) }.isEmpty())
    }

    @Test
    fun `a gap in tracking or a moved area starts afresh`() {
        feed(fix(0, 2_000.0))
        tracker.reset()
        assertTrue(feed(fix(60, 0.0), fix(120, 0.0)).isEmpty())
        tracker.setAreas(listOf(home.copy(lat = 1.0)))
        assertTrue(feed(fix(180, 0.0), fix(240, 0.0)).isEmpty())
    }

    @Test
    fun `renaming an area or adding a contact keeps what is known`() {
        feed(fix(0, 2_000.0))
        tracker.setAreas(listOf(home.copy(name = "House"), home.copy(name = "House", recipientDeviceId = "other")))
        assertEquals(1, feed(fix(60, 0.0), fix(120, 0.0)).size)
    }

    @Test
    fun `an older fix is ignored`() {
        feed(fix(100, 2_000.0), fix(160, 0.0))
        assertTrue(feed(fix(50, 0.0), fix(160, 0.0)).isEmpty())
    }

    @Test
    fun `a polygon is entered through its own outline`() {
        // About 1.1 km square; its corner lies inside the bounding circle but outside the ring.
        val square = home.copy(polygon = "0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0")
        tracker.setAreas(listOf(square))
        fun at(sec: Long, lat: Double, lng: Double) = OwnFix(lat, lng, 10f, sec * 1000, sec * 1000)
        assertTrue(feed(at(0, 0.02, 0.02), at(60, 0.005, 0.0110), at(120, 0.005, 0.0110)).isEmpty())
        assertEquals(1, feed(at(180, 0.005, 0.005), at(240, 0.005, 0.005)).size)
    }

    @Test
    fun `only contacts whose trigger and schedule match are told`() {
        val weekdays = """[{"id":"r","label":"","days":31,"startMinute":480,"endMinute":600}]"""
        val rows = listOf(
            home.copy(recipientDeviceId = "enter", triggerOn = "ENTER"),
            home.copy(recipientDeviceId = "exit", triggerOn = "EXIT"),
            home.copy(recipientDeviceId = "scheduled", scheduleRules = weekdays),
            // Unreadable rules must not turn into "always".
            home.copy(recipientDeviceId = "corrupt", scheduleRules = "nonsense"),
            home.copy(geofenceId = "work", recipientDeviceId = "elsewhere")
        )
        fun told(entered: Boolean, minute: Int) =
            announcementsFor(AreaCrossing("home", entered, 0), rows, now = 0 to minute).map { it.recipientDeviceId }
        assertEquals(listOf("enter", "scheduled"), told(entered = true, minute = 500))
        assertEquals(listOf("enter"), told(entered = true, minute = 700))
        assertEquals(listOf("exit", "scheduled"), told(entered = false, minute = 500))
    }
}

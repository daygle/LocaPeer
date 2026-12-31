package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailRecorderTest {
    private val trail = TrailRecorder()

    /** [north] and [east] in metres from 0,0, taken at second [at]. */
    private fun fix(at: Int, north: Int, east: Int, accuracy: Float = 5f) = ReportedFix(
        lat = 1.0 + north / 111_320.0, lng = 1.0 + east / 111_320.0, accuracy = accuracy, elapsedNanos = at * 1_000_000_000L
    )

    private fun add(vararg fixes: ReportedFix) = fixes.forEach { trail.add(it, "DRIVING") }

    private fun take(end: ReportedFix, maxAccuracyM: Int = 0) =
        trail.take(end, end.elapsedNanos, maxAccuracyM).map { it.fix }

    /** A heartbeat has gone out from 0,0 at second 1. */
    private fun started() = take(fix(1, 0, 0))

    @Test fun `a corner is kept, a straight road adds nothing`() {
        started()
        add(fix(10, 200, 0), fix(20, 400, 3), fix(30, 600, 0))
        assertEquals(emptyList<ReportedFix>(), take(fix(40, 800, 0)))

        val corner = fix(60, 1200, 0)
        add(fix(50, 1000, 0), corner, fix(70, 1200, 200))
        assertEquals(listOf(corner), take(fix(80, 1200, 400)))
    }

    @Test fun `there and back again shows where the turn was`() {
        started()
        val turn = fix(20, 500, 0)
        add(fix(10, 250, 0), turn, fix(30, 250, 0))
        assertEquals(listOf(turn), take(fix(40, 0, 0)))
    }

    @Test fun `scatter within the accuracy radius is no bend`() {
        started()
        add(fix(10, 100, 30, accuracy = 40f), fix(20, 200, -30, accuracy = 40f))
        assertEquals(emptyList<ReportedFix>(), take(fix(30, 300, 0)))
        // The same way, measured well.
        add(fix(40, 400, 30), fix(50, 500, -30))
        assertEquals(2, take(fix(60, 600, 0)).size)
    }

    @Test fun `an inaccurate position is left out`() {
        started()
        add(fix(10, 500, 500, accuracy = 80f), fix(20, 500, 400, accuracy = 30f))
        assertEquals("over the sharing limit", emptyList<ReportedFix>(), take(fix(30, 1000, 0), maxAccuracyM = 20))
    }

    @Test fun `only what lies between the two heartbeats is taken, once`() {
        started()
        val bend = fix(20, 500, 500)
        add(bend, fix(40, 900, -500))
        // The heartbeat carries the position of second 30 but goes out at 45.
        assertEquals(listOf(bend), trail.take(fix(30, 1000, 0), 45_000_000_000L, 0).map { it.fix })
        add(fix(44, 1000, 500))
        assertEquals(emptyList<ReportedFix>(), take(fix(60, 2000, 0)))
    }

    @Test fun `after clearing, nothing from before is left`() {
        started()
        add(fix(10, 500, 500))
        trail.clear()
        assertEquals(emptyList<ReportedFix>(), take(fix(20, 1000, 0)))
    }

    @Test fun `a long winding road stays within the limit and keeps its widest bends`() {
        started()
        val wide = fix(500, 50_000, 3_000)
        for (i in 2..1000) if (i == 500) add(wide) else add(fix(i, i * 100, if (i % 2 == 0) 40 else -40))
        val taken = take(fix(1001, 100_100, 0))
        assertTrue("${taken.size}", taken.size in 1..TrailRecorder.MAX_POINTS)
        assertTrue(wide in taken)
        assertEquals(taken.sortedBy { it.elapsedNanos }, taken)
    }

    @Test fun `it works across the date line`() {
        fun at(second: Int, lng: Double, lat: Double = 0.5) =
            ReportedFix(lat = lat, lng = lng, accuracy = 5f, elapsedNanos = second * 1_000_000_000L)
        take(at(1, 179.99))
        add(at(10, -179.999))
        assertEquals(emptyList<ReportedFix>(), take(at(20, -179.99)))
        val bend = at(30, 179.999, lat = 0.51)
        add(bend)
        assertEquals(listOf(bend), take(at(40, 179.98)))
    }
}

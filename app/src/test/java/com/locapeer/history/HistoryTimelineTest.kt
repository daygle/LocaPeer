package com.locapeer.history

import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.ReadingStatus
import com.locapeer.data.entity.RejectReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTimelineTest {

    /** [north] is metres north of home. */
    private fun at(
        minute: Int,
        north: Double,
        motion: String = "STATIONARY",
        accuracy: Float = 10f,
        reason: RejectReason? = null,
        sos: Boolean = false,
    ): HeartbeatEntity {
        val noPosition = reason == RejectReason.NO_FIX || reason == RejectReason.PERMISSION_DENIED
        return HeartbeatEntity(
            id = minute + 1L,
            deviceId = "dev",
            displayName = "Test",
            timestamp = minute * 60_000L,
            lat = if (noPosition) 0.0 else 51.5 + north / 111_195.0,
            lng = if (noPosition) 0.0 else -0.12,
            accuracy = accuracy,
            battery = 80,
            motionState = motion,
            isSos = sos,
            expectedIntervalSeconds = 900,
            status = if (reason == null) ReadingStatus.ACCEPTED.dbValue else ReadingStatus.REJECTED.dbValue,
            rejectReason = reason?.code,
        )
    }

    private fun shape(entries: List<HistoryListEntry>) = entries.map {
        when (it) {
            is HistoryListEntry.Reading -> "R${it.ping.timestamp / 60_000}"
            is HistoryListEntry.Gap -> "G${it.count}"
            is HistoryListEntry.Stop -> "S${it.startMs / 60_000}-${it.endMs / 60_000}"
            is HistoryListEntry.Trip -> "T${it.startMs / 60_000}-${it.endMs / 60_000}"
        }
    }

    private fun build(vararg pings: HeartbeatEntity) = HistoryTimeline.build(pings.toList())

    @Test
    fun `a night at home is one stop`() {
        val entries = HistoryTimeline.build((0..480 step 15).map { at(it, 0.0) })
        assertEquals(listOf("S0-480"), shape(entries))
        assertEquals(33, (entries.single() as HistoryListEntry.Stop).readings.size)
    }

    @Test
    fun `drift labelled as walking stays one stop`() {
        val drift = listOf(0.0, 60.0, -40.0, 80.0, -70.0, 30.0)
        val entries = HistoryTimeline.build(drift.mapIndexed { i, m -> at(i * 15, m, motion = "WALKING") })
        assertEquals(listOf("S0-75"), shape(entries))
    }

    @Test
    fun `a coarse reading may drift further than a precise one`() {
        assertEquals(listOf("S0-45"), shape(build(at(0, 0.0), at(15, 0.0), at(30, 220.0, accuracy = 150f), at(45, 0.0))))
        assertEquals(3, build(at(0, 0.0), at(15, 0.0), at(30, 220.0), at(45, 0.0), at(60, 0.0)).size)
    }

    @Test
    fun `a brief wobble does not split a stop`() {
        val entries = build(at(0, 0.0), at(5, 0.0), at(10, 0.0), at(14, 250.0), at(18, 0.0), at(25, 0.0), at(30, 0.0))
        assertEquals(listOf("S0-30"), shape(entries))
    }

    @Test
    fun `stop, trip, stop with distance and motion`() {
        val entries = build(
            at(0, 0.0), at(15, 0.0),
            at(20, 1000.0, "DRIVING"), at(25, 3000.0, "DRIVING"), at(30, 4000.0, "WALKING"),
            at(35, 5000.0), at(50, 5000.0),
        )
        assertEquals(listOf("S0-15", "T15-35", "S35-50"), shape(entries))
        val trip = entries[1] as HistoryListEntry.Trip
        assertEquals(5000.0, trip.distanceM, 5.0)
        assertEquals("DRIVING", trip.motionState)
        assertEquals(3, trip.readings.size)
    }

    @Test
    fun `a move between two updates is still a trip`() {
        val entries = build(at(0, 0.0), at(15, 0.0), at(30, 5000.0), at(45, 5000.0))
        assertEquals(listOf("S0-15", "T15-30", "S30-45"), shape(entries))
        val trip = entries[1] as HistoryListEntry.Trip
        assertTrue(trip.readings.isEmpty())
        assertNull(trip.motionState)
    }

    @Test
    fun `a day that starts and ends on the move keeps both trips`() {
        val entries = build(at(0, 0.0), at(5, 900.0), at(10, 2000.0), at(25, 2000.0), at(30, 3000.0))
        assertEquals(listOf("T0-10", "S10-25", "T25-30"), shape(entries))
    }

    @Test
    fun `a dense walk is a trip, not a chain of stops`() {
        val entries = HistoryTimeline.build((0..30).map { at(it, it * 80.0, "WALKING") })
        assertEquals(listOf("T0-30"), shape(entries))
    }

    @Test
    fun `a few minutes in one place is a stop, not a trip`() {
        assertEquals(listOf("S0-5"), shape(build(at(0, 0.0), at(5, 10.0))))
    }

    @Test
    fun `a lone reading keeps its own row`() {
        assertEquals(listOf("R0"), shape(build(at(0, 0.0))))
        assertTrue(HistoryTimeline.build(emptyList()).isEmpty())
    }

    @Test
    fun `sos always has its own row`() {
        val entries = build(at(0, 0.0), at(15, 0.0), at(16, 0.0, sos = true), at(30, 0.0), at(45, 0.0))
        assertEquals(listOf("S0-15", "R16", "S30-45"), shape(entries))
    }

    @Test
    fun `a short outage is absorbed and a long one is shown`() {
        val none = RejectReason.NO_FIX
        val short = build(at(0, 0.0), at(15, 0.0), at(25, 0.0, reason = none), at(35, 0.0))
        assertEquals(listOf("S0-35"), shape(short))
        assertEquals(4, (short.single() as HistoryListEntry.Stop).readings.size)

        val long = build(
            at(0, 0.0), at(15, 0.0), at(30, 0.0, reason = none), at(45, 0.0, reason = none),
            at(60, 0.0), at(75, 0.0)
        )
        assertEquals(listOf("S0-15", "G2", "S60-75"), shape(long))
    }

    @Test
    fun `withdrawn permission is always shown`() {
        val entries = build(at(0, 0.0), at(15, 0.0), at(20, 0.0, reason = RejectReason.PERMISSION_DENIED), at(25, 0.0), at(40, 0.0))
        assertEquals(listOf("S0-15", "G1", "S25-40"), shape(entries))
    }

    @Test
    fun `silence is not claimed as time spent there`() {
        val entries = build(at(0, 0.0), at(15, 0.0), at(300, 0.0), at(315, 0.0))
        assertEquals(listOf("S0-15", "S300-315"), shape(entries))
    }

    @Test
    fun `rejected positions never shape a span`() {
        val coarse = RejectReason.TOO_IMPRECISE
        val inside = build(at(0, 0.0), at(15, 0.0), at(20, 9000.0, reason = coarse), at(30, 0.0))
        assertEquals(listOf("S0-30"), shape(inside))

        val outside = build(at(0, 9000.0, reason = coarse), at(15, 0.0), at(30, 0.0), at(45, 9000.0, reason = coarse))
        assertEquals(listOf("R0", "S15-30", "R45"), shape(outside))
    }

    @Test
    fun `every reading appears exactly once`() {
        val pings = (0..600 step 5).map { m ->
            when {
                m % 95 == 0 -> at(m, 0.0, reason = RejectReason.NO_FIX)
                m % 70 == 0 -> at(m, 5000.0, reason = RejectReason.TOO_IMPRECISE)
                m == 300 -> at(m, 0.0, sos = true)
                else -> at(m, if ((m / 100) % 2 == 0) 0.0 else m * 40.0, "WALKING")
            }
        }
        val ids = HistoryTimeline.build(pings).flatMap {
            when (it) {
                is HistoryListEntry.Reading -> listOf(it.ping.id)
                is HistoryListEntry.Span -> it.readings.map { p -> p.id }
                is HistoryListEntry.Gap -> pings.filter { p -> p.timestamp in it.firstMs..it.lastMs }.map { p -> p.id }
            }
        }
        assertEquals(pings.map { it.id }, ids)
    }
}

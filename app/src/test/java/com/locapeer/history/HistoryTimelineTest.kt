package com.locapeer.history

import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.ReadingStatus
import com.locapeer.data.entity.RejectReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        speed: Float = 0f,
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
            speed = speed,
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

    /** Home until minute 15, 8 km to the shops by minute 25, [visit], and home again from [leave]. */
    private fun outing(leave: Int, vararg visit: HeartbeatEntity): List<HeartbeatEntity> =
        listOf(at(0, 0.0), at(15, 0.0)) +
            (16..24).map { at(it, (it - 15) * 800.0, "DRIVING") } +
            visit +
            (1..9).map { at(leave + it, 8000.0 - it * 800.0, "DRIVING") } +
            listOf(at(leave + 10, 0.0), at(leave + 25, 0.0))

    private fun motions(entries: List<HistoryListEntry>) =
        entries.filterIsInstance<HistoryListEntry.Trip>().map { it.motionState }

    @Test
    fun `a short walk between two drives is a stop of its own`() {
        val entries = HistoryTimeline.build(
            outing(33, at(25, 8000.0, "DRIVING"), at(30, 8060.0, "WALKING"), at(33, 8000.0, "DRIVING"))
        )
        assertEquals(listOf("S0-15", "T15-25", "S25-33", "T33-43", "S43-58"), shape(entries))
        assertEquals(listOf("DRIVING", "DRIVING"), motions(entries))
        val visit = entries[2] as HistoryListEntry.Stop
        assertEquals(3, visit.readings.size)
        assertFalse(visit.isApproximate)
    }

    @Test
    fun `a visit with one reading gets estimated times`() {
        val entries = HistoryTimeline.build(outing(40, at(30, 8060.0, "WALKING")))
        assertEquals(listOf("S0-15", "T15-25", "S25-39", "T39-50", "S50-65"), shape(entries))
        val visit = entries[2] as HistoryListEntry.Stop
        assertTrue(visit.isApproximate)
        assertEquals(entries[1].let { (it as HistoryListEntry.Trip).endMs }, visit.startMs)
        assertEquals(entries[3].let { (it as HistoryListEntry.Trip).startMs }, visit.endMs)
    }

    @Test
    fun `attempts without a fix indoors belong to the visit`() {
        val none = RejectReason.NO_FIX
        val entries = HistoryTimeline.build(
            outing(40, at(28, 8060.0, "WALKING"), at(33, 0.0, reason = none), at(38, 0.0, reason = none))
        )
        assertEquals(listOf("S0-15", "T15-25", "S25-39", "T39-50", "S50-65"), shape(entries))
        assertEquals(3, (entries[2] as HistoryListEntry.Stop).readings.size)
    }

    @Test
    fun `walking around a large centre is one stop`() {
        val entries = HistoryTimeline.build(
            outing(
                45, at(25, 8000.0, "DRIVING"), at(30, 8250.0, "WALKING"), at(35, 8500.0, "WALKING"),
                at(40, 8250.0, "WALKING"), at(45, 8000.0, "DRIVING")
            )
        )
        assertEquals(5, entries.size)
        assertEquals(3, (entries[2] as HistoryListEntry.Stop).readings.size)
        assertEquals(listOf("DRIVING", "DRIVING"), motions(entries))
    }

    @Test
    fun `a longer walk between two drives is a walking trip`() {
        val entries = HistoryTimeline.build(
            outing(
                50, at(25, 8000.0, "DRIVING"), at(30, 8400.0, "WALKING"), at(35, 8800.0, "WALKING"),
                at(40, 9200.0, "WALKING"), at(45, 8600.0, "WALKING"), at(50, 8000.0, "DRIVING")
            )
        )
        assertEquals(5, entries.size)
        assertEquals(listOf("DRIVING", "WALKING", "DRIVING"), motions(entries))
        assertEquals(1400.0, (entries[2] as HistoryListEntry.Trip).distanceM, 5.0)
    }

    @Test
    fun `a short drive whose only reading is at the visit is still a drive`() {
        val entries = build(
            at(0, 0.0), at(15, 0.0), at(18, 2000.0, "DRIVING"), at(22, 2060.0, "WALKING"),
            at(27, 2000.0, "DRIVING"), at(30, 0.0), at(45, 0.0),
        )
        assertEquals(listOf("S0-15", "T15-18", "S18-27", "T27-30", "S30-45"), shape(entries))
        assertEquals(listOf("DRIVING", "DRIVING"), motions(entries))
    }

    @Test
    fun `traffic labelled as walking stays in the drive`() {
        // Still covering ground, or still at driving speed.
        val moving = HistoryTimeline.build(outing(30, at(25, 8000.0, "WALKING"), at(30, 8800.0, "DRIVING")))
        assertEquals(listOf("S0-15", "T15-40", "S40-55"), shape(moving))
        val fast = HistoryTimeline.build(outing(40, at(30, 8060.0, "WALKING", speed = 12f)))
        assertEquals(listOf("S0-15", "T15-50", "S50-65"), shape(fast))
    }

    @Test
    fun `a walk to or from the car stays in the drive`() {
        val entries = build(
            at(0, 0.0), at(15, 0.0), at(20, 300.0, "WALKING"),
            at(25, 4000.0, "DRIVING"), at(30, 8000.0, "DRIVING"), at(35, 8300.0, "WALKING"),
            at(40, 8700.0), at(55, 8700.0),
        )
        assertEquals(listOf("S0-15", "T15-40", "S40-55"), shape(entries))
    }

    @Test
    fun `two visits on one outing are both shown, each reading once`() {
        val pings = (0..5).map { at(it, it * 800.0, "DRIVING") } + at(10, 4600.0, "WALKING") +
            (18..23).map { at(it, 4600.0 + (it - 17) * 800.0, "DRIVING") } + at(30, 9900.0, "WALKING") +
            (38..42).map { at(it, 9900.0 + (it - 37) * 800.0, "DRIVING") }
        val entries = HistoryTimeline.build(pings)
        assertEquals(listOf("T", "S", "T", "S", "T"), shape(entries).map { it.take(1) })
        assertEquals(pings.map { it.id }, entries.flatMap { (it as HistoryListEntry.Span).readings }.map { it.id })
        assertEquals(entries.size, entries.map { (it is HistoryListEntry.Stop) to it.key }.toSet().size)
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

    @Test
    fun `a stay across the 180th meridian is one stop`() {
        fun lng(minute: Int, value: Double) = at(minute, 0.0).copy(lat = -16.8, lng = value)
        assertEquals(
            listOf("S0-45"),
            shape(build(lng(0, 179.9999), lng(15, -179.9999), lng(30, 179.9998), lng(45, -179.9998)))
        )
    }
}

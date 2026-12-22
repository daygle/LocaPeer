package com.locapeer.history

import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.RejectReason
import com.locapeer.util.GeoMath

/**
 * Turns a day of readings into stops and trips. Pure Kotlin so it is unit-testable.
 *
 * Stops come from distance and time, not from the reported motion state: GPS drift can label a
 * phone lying on a table "walking". Only accepted readings shape a span. SOS readings, long
 * outages and readings outside any span keep a row of their own, so grouping never hides them.
 */
object HistoryTimeline {

    /** How far a reading may sit from the middle of a stop and still belong to it. */
    private const val STOP_RADIUS_M = 100.0

    /** A coarse reading may drift further, but only by this much of its own accuracy radius. */
    private const val MAX_ACCURACY_ALLOWANCE_M = 150.0

    private const val MIN_STOP_MS = 10 * 60_000L

    /** Two stops this close, separated only by a brief wobble, are the same place. */
    private const val SAME_PLACE_M = 150.0
    private const val MAX_WOBBLE_M = 300.0

    /** A run without a fix up to this long (a tunnel, a lift) doesn't interrupt a span. */
    private const val MAX_BRIDGED_OUTAGE_MS = 30 * 60_000L

    /** Longer silence than this means nobody knows where the person was in between. */
    private const val MIN_SILENCE_MS = 60 * 60_000L
    private const val MISSED_UPDATES = 3

    /** [chronological] is oldest first; the result keeps that order. */
    fun build(chronological: List<HeartbeatEntity>): List<HistoryListEntry> {
        val out = mutableListOf<HistoryListEntry>()
        // Starts and ends with an accepted reading; rejected attempts may sit in between.
        val run = mutableListOf<HeartbeatEntity>()
        // Rejected attempts since the last accepted reading, not yet known to be inside a span.
        val pending = mutableListOf<HeartbeatEntity>()

        fun flush() {
            if (run.isNotEmpty()) out += segment(run.toList())
            out += HistoryListGrouping.group(pending)
            run.clear()
            pending.clear()
        }

        for (ping in chronological) {
            when {
                ping.isSos -> {
                    flush()
                    out += HistoryListEntry.Reading(ping)
                }
                !ping.isAccepted -> pending += ping
                else -> {
                    val last = run.lastOrNull()
                    if (last == null || breaks(last, ping, pending)) flush()
                    run += pending
                    pending.clear()
                    run += ping
                }
            }
        }
        flush()
        return out
    }

    private fun breaks(last: HeartbeatEntity, next: HeartbeatEntity, between: List<HeartbeatEntity>): Boolean {
        if (between.any { it.parsedRejectReason == RejectReason.PERMISSION_DENIED }) return true
        val elapsed = next.timestamp - last.timestamp
        if (between.any { !it.hasMappedPosition() } && elapsed > MAX_BRIDGED_OUTAGE_MS) return true
        return elapsed > maxOf(MIN_SILENCE_MS, last.expectedIntervalSeconds * 1000 * MISSED_UPDATES)
    }

    private fun segment(run: List<HeartbeatEntity>): List<HistoryListEntry> {
        val points = run.filter { it.isAccepted }
        if (points.size == 1) return listOf(HistoryListEntry.Reading(points.single()))

        val stops = mergeWobbles(points, findStops(points))
        // A stretch too short to count as a stop, but that never left the spot either.
        if (stops.isEmpty() && fitsOnePlace(points)) return listOf(stop(points, run))

        // Rejected attempts go with the accepted reading before them.
        val position = HashMap<Long, Int>(run.size)
        run.forEachIndexed { index, ping -> position[ping.id] = index }
        fun rows(from: Int, untilExclusive: Int): List<HeartbeatEntity> = run.subList(
            position.getValue(points[from].id),
            if (untilExclusive < points.size) position.getValue(points[untilExclusive].id) else run.size
        )

        val out = mutableListOf<HistoryListEntry>()
        var next = 0
        for (range in stops) {
            // From the first reading, or from the end of one stop to the start of the next.
            if (range.first > 0) out += trip(points, next, range.first, rows(next, range.first))
            out += stop(points.subList(range.first, range.last + 1), rows(range.first, range.last + 1))
            next = range.last + 1
        }
        if (next < points.size) out += trip(points, next, points.size, rows(next, points.size))
        return out
    }

    /** Index ranges of [points] that stay within the stop radius for long enough. */
    private fun findStops(points: List<HeartbeatEntity>): List<IntRange> {
        val stops = mutableListOf<IntRange>()
        var start = 0
        while (start < points.size) {
            var lat = points[start].lat
            var lng = points[start].lng
            var end = start
            while (end + 1 < points.size && isAt(points[end + 1], lat, lng)) {
                end++
                val count = end - start + 1
                lat += (points[end].lat - lat) / count
                lng += (points[end].lng - lng) / count
            }
            if (points[end].timestamp - points[start].timestamp >= MIN_STOP_MS) {
                stops += start..end
                start = end + 1
            } else {
                start++
            }
        }
        return stops
    }

    private fun mergeWobbles(points: List<HeartbeatEntity>, stops: List<IntRange>): List<IntRange> {
        val merged = mutableListOf<IntRange>()
        for (stop in stops) {
            val previous = merged.lastOrNull()
            if (previous != null && isWobble(points, previous, stop)) {
                merged[merged.lastIndex] = previous.first..stop.last
            } else {
                merged += stop
            }
        }
        return merged
    }

    private fun isWobble(points: List<HeartbeatEntity>, a: IntRange, b: IntRange): Boolean {
        val (lat, lng) = centre(points.subList(a.first, a.last + 1))
        val (otherLat, otherLng) = centre(points.subList(b.first, b.last + 1))
        if (GeoMath.haversineMetres(lat, lng, otherLat, otherLng) > SAME_PLACE_M) return false
        val between = points.subList(a.last + 1, b.first)
        if (between.isEmpty()) return true
        return points[b.first].timestamp - points[a.last].timestamp <= MIN_STOP_MS &&
            between.all { GeoMath.haversineMetres(lat, lng, it.lat, it.lng) <= MAX_WOBBLE_M }
    }

    private fun fitsOnePlace(points: List<HeartbeatEntity>): Boolean {
        val (lat, lng) = centre(points)
        return points.all { isAt(it, lat, lng) }
    }

    private fun isAt(ping: HeartbeatEntity, lat: Double, lng: Double): Boolean {
        val allowance = ping.accuracy.toDouble().coerceIn(0.0, MAX_ACCURACY_ALLOWANCE_M)
        return GeoMath.haversineMetres(lat, lng, ping.lat, ping.lng) <= STOP_RADIUS_M + allowance
    }

    private fun centre(points: List<HeartbeatEntity>): Pair<Double, Double> =
        points.map { it.lat }.average() to points.map { it.lng }.average()

    private fun stop(points: List<HeartbeatEntity>, rows: List<HeartbeatEntity>) = HistoryListEntry.Stop(
        startMs = points.first().timestamp,
        endMs = points.last().timestamp,
        readings = rows,
        key = points.first().id,
    )

    /** The move covering own points [from] until [until], joined to the stops on either side. */
    private fun trip(points: List<HeartbeatEntity>, from: Int, until: Int, rows: List<HeartbeatEntity>): HistoryListEntry.Trip {
        val path = points.subList((from - 1).coerceAtLeast(0), (until + 1).coerceAtMost(points.size))
        return HistoryListEntry.Trip(
            startMs = path.first().timestamp,
            endMs = path.last().timestamp,
            distanceM = path.zipWithNext { a, b -> GeoMath.haversineMetres(a.lat, a.lng, b.lat, b.lng) }.sum(),
            motionState = points.subList(from, until)
                .map { it.motionState.uppercase() }
                .filterNot { it == "STATIONARY" || it == "UNKNOWN" || it.isBlank() }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key,
            readings = rows,
            key = path.first().id,
        )
    }
}

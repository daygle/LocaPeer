package com.locapeer.history

import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.RejectReason
import com.locapeer.util.GeoMath

/**
 * Turns a day of readings into stops and trips. Pure Kotlin so it is unit-testable.
 *
 * Stops come from distance and time, not from the reported motion state: GPS drift can label a
 * phone lying on a table "walking". The one exception is time on foot between two rides (see
 * [findVisit]), which is often too short, or has too few readings, to show up as a stop.
 * Only accepted readings shape a span. SOS readings, long outages and readings outside any span
 * keep a row of their own, so grouping never hides them.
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

    /** Time on foot between two rides counts from this long, travel to and from it taken off. */
    private const val MIN_VISIT_MS = 5 * 60_000L

    /** Readings on foot within this distance of their middle are one place, such as a mall. */
    private const val VISIT_RADIUS_M = 300.0

    /**
     * Speed assumed for the ride up to and away from a visit. Deliberately slow: it makes the
     * visit look shorter, so slow traffic mislabelled as walking rarely counts as one.
     */
    private const val RIDE_MPS = 10.0

    /** A reading faster than this was not taken on foot, whatever its label says. */
    private const val MAX_FOOT_MPS = 4f

    /** Below this, a visit's times are close enough to its readings to be shown as exact. */
    private const val MAX_EXACT_MS = 60_000L

    private val FOOT_STATES = setOf("WALKING", "RUNNING")
    private val RIDE_STATES = setOf("DRIVING", "CYCLING")

    /** Points [first]..[last] on foot between two rides, with the estimated time spent there. */
    private class Visit(val first: Int, val last: Int, val startMs: Long, val endMs: Long)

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
            if (range.first > 0) out += legs(points, next, range.first, ::rows)
            out += stop(points.subList(range.first, range.last + 1), rows(range.first, range.last + 1))
            next = range.last + 1
        }
        if (next < points.size) out += legs(points, next, points.size, ::rows)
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
                lng += GeoMath.normaliseLngDelta(points[end].lng - lng) / count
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

    /** The move over points [from] until [until], split where the person got out and walked. */
    private fun legs(
        points: List<HeartbeatEntity>,
        from: Int,
        until: Int,
        rows: (Int, Int) -> List<HeartbeatEntity>,
    ): List<HistoryListEntry> {
        val out = mutableListOf<HistoryListEntry>()
        var next = from
        var startMs: Long? = null
        var rideState: String? = null
        var search = from
        while (search < until) {
            // Only what lies between two rides: a walk to the car belongs to the trip.
            val foot = (search until until).firstOrNull { points[it].isOnFoot() } ?: break
            var last = foot
            var end = foot
            while (end + 1 < until && !points[end + 1].isRide()) {
                end++
                if (points[end].isOnFoot()) last = end
            }
            search = end + 1
            val rideBefore = (next until foot).lastOrNull { points[it].isRide() } ?: continue
            if (end + 1 >= until) continue
            val visit = findVisit(points, next, until, foot..last) ?: continue

            // The only readings of a short ride can be the ones taken at the visit itself.
            out += trip(points, next, visit.first, rows(next, visit.first), startMs, visit.startMs)
                .withMotion(rideState ?: points[rideBefore].motionState)
            val own = points.subList(visit.first, visit.last + 1)
            val ownRows = rows(visit.first, visit.last + 1)
            out += if (staysWithin(own, VISIT_RADIUS_M)) {
                HistoryListEntry.Stop(
                    startMs = visit.startMs,
                    endMs = visit.endMs,
                    readings = ownRows,
                    key = own.first().id,
                    isApproximate = own.first().timestamp - visit.startMs > MAX_EXACT_MS ||
                        visit.endMs - own.last().timestamp > MAX_EXACT_MS,
                )
            } else {
                HistoryListEntry.Trip(
                    startMs = visit.startMs,
                    endMs = visit.endMs,
                    distanceM = pathMetres(own),
                    motionState = mainMotion(own.filter { it.isOnFoot() }),
                    readings = ownRows,
                    key = own.first().id,
                )
            }
            next = visit.last + 1
            startMs = visit.endMs
            rideState = points[end + 1].motionState
            search = maxOf(search, next)
        }
        val rest = trip(points, next, until, rows(next, until), startMs)
        out += rideState?.let { rest.withMotion(it) } ?: rest
        return out
    }

    /** Falls back to [state] when no reading of the trip's own says how the person moved. */
    private fun HistoryListEntry.Trip.withMotion(state: String) =
        if (motionState == null) copy(motionState = state.uppercase()) else this

    /**
     * The visit around the readings on [foot], or null when they are more likely slow traffic
     * mislabelled as walking. One reading can be all there is of a visit: updates are minutes
     * apart on foot and often fail indoors. So its length comes from the readings either side,
     * minus the time the ride between them and the visit would have taken.
     */
    private fun findVisit(points: List<HeartbeatEntity>, from: Int, until: Int, foot: IntRange): Visit? {
        // The label can lag, so readings at the same spot are part of the visit too.
        var first = foot.first
        while (first > from && metres(points[first - 1], points[foot.first]) <= SAME_PLACE_M) first--
        var last = foot.last
        while (last + 1 < until && metres(points[last + 1], points[foot.last]) <= SAME_PLACE_M) last++

        val before = points.getOrNull(first - 1) ?: return null
        val after = points.getOrNull(last + 1) ?: return null
        // Next to a stop at the same place, there is no ride in between to show.
        if (metres(before, points[first]) <= SAME_PLACE_M || metres(after, points[last]) <= SAME_PLACE_M) return null

        val arrival = before.timestamp + rideMs(before, points[first])
        val departure = after.timestamp - rideMs(points[last], after)
        if (departure - arrival < MIN_VISIT_MS) return null
        return Visit(
            first = first,
            last = last,
            startMs = arrival.coerceAtMost(points[first].timestamp),
            endMs = departure.coerceAtLeast(points[last].timestamp),
        )
    }

    private fun rideMs(a: HeartbeatEntity, b: HeartbeatEntity): Long = (metres(a, b) / RIDE_MPS * 1000).toLong()

    private fun metres(a: HeartbeatEntity, b: HeartbeatEntity): Double =
        GeoMath.haversineMetres(a.lat, a.lng, b.lat, b.lng)

    private fun HeartbeatEntity.isOnFoot() = motionState.uppercase() in FOOT_STATES && speed <= MAX_FOOT_MPS

    private fun HeartbeatEntity.isRide() = motionState.uppercase() in RIDE_STATES

    private fun staysWithin(points: List<HeartbeatEntity>, radiusM: Double): Boolean {
        val (lat, lng) = centre(points)
        return points.all { GeoMath.haversineMetres(lat, lng, it.lat, it.lng) <= radiusM }
    }

    private fun fitsOnePlace(points: List<HeartbeatEntity>): Boolean {
        val (lat, lng) = centre(points)
        return points.all { isAt(it, lat, lng) }
    }

    private fun isAt(ping: HeartbeatEntity, lat: Double, lng: Double): Boolean {
        val allowance = ping.accuracy.toDouble().coerceIn(0.0, MAX_ACCURACY_ALLOWANCE_M)
        return GeoMath.haversineMetres(lat, lng, ping.lat, ping.lng) <= STOP_RADIUS_M + allowance
    }

    private fun centre(points: List<HeartbeatEntity>): Pair<Double, Double> {
        // Averaged as offsets from the first one: around 180° a plain average lands on the other
        // side of the world.
        val base = points.first().lng
        return points.map { it.lat }.average() to
            base + points.map { GeoMath.normaliseLngDelta(it.lng - base) }.average()
    }

    private fun stop(points: List<HeartbeatEntity>, rows: List<HeartbeatEntity>) = HistoryListEntry.Stop(
        startMs = points.first().timestamp,
        endMs = points.last().timestamp,
        readings = rows,
        key = points.first().id,
    )

    /**
     * The move covering own points [from] until [until], joined to the spans on either side.
     * [startMs] and [endMs] replace the times of the joined readings next to a visit, which
     * can begin before its first reading and end after its last.
     */
    private fun trip(
        points: List<HeartbeatEntity>,
        from: Int,
        until: Int,
        rows: List<HeartbeatEntity>,
        startMs: Long? = null,
        endMs: Long? = null,
    ): HistoryListEntry.Trip {
        val path = points.subList((from - 1).coerceAtLeast(0), (until + 1).coerceAtMost(points.size))
        return HistoryListEntry.Trip(
            startMs = startMs ?: path.first().timestamp,
            endMs = endMs ?: path.last().timestamp,
            distanceM = pathMetres(path),
            motionState = mainMotion(points.subList(from, until)),
            readings = rows,
            key = path.first().id,
        )
    }

    private fun pathMetres(path: List<HeartbeatEntity>): Double = path.zipWithNext(::metres).sum()

    private fun mainMotion(points: List<HeartbeatEntity>): String? = points
        .map { it.motionState.uppercase() }
        .filterNot { it == "STATIONARY" || it == "UNKNOWN" || it.isBlank() }
        .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
}

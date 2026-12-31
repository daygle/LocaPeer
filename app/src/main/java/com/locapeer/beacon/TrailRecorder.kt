package com.locapeer.beacon

import com.locapeer.util.GeoMath
import kotlin.math.cos
import kotlin.math.hypot

/** A position passed on the way from one regular heartbeat to the next. */
internal data class TrailFix(val fix: ReportedFix, val motionState: String)

/**
 * Collects the positions between two regular heartbeats. The phone gets a location more often than
 * it sends one, so without these a drive is drawn as straight lines between points a minute apart.
 * They cost no GPS work and no message of their own: they travel with the next heartbeat.
 *
 * Only the ones that show a bend are kept (Douglas-Peucker), so a straight road adds nothing. How
 * far a position must lie off the straight line grows with its own accuracy radius, so GPS scatter
 * is not taken for a bend.
 *
 * Fixes must already have passed [LocationFilter]: an outlier lies the furthest off the line, so it
 * would be the first to be kept. Main thread only.
 */
internal class TrailRecorder {

    companion object {
        /** A position less accurate than this says too little about the road taken. */
        const val MAX_ACCURACY_M = 50f

        /** The most positions one heartbeat carries. The least telling ones go first. */
        const val MAX_POINTS = 40

        /** Memory bound, reached when another app has the phone locate itself every few seconds. */
        private const val MAX_BUFFERED = 240

        /** A position this close to the straight line is no bend: about the width of a road. */
        private const val MIN_OFFSET_M = 15.0
        private const val METRES_PER_DEGREE = 111_320.0
    }

    private val buffer = ArrayList<TrailFix>()

    /** The position of the last heartbeat, where the next stretch starts. */
    private var start: ReportedFix? = null
    private var coveredUntilNs = 0L

    /** Forgets everything so far: it must not be sent, or no longer leads to the next heartbeat. */
    fun clear() {
        buffer.clear()
        start = null
    }

    fun add(fix: ReportedFix, motionState: String) {
        if (!fix.hasPosition || fix.elapsedNanos <= coveredUntilNs || fix.accuracy > MAX_ACCURACY_M) return
        if (!fix.speed.isFinite() || !fix.bearing.isFinite()) return
        if (buffer.isNotEmpty() && fix.elapsedNanos <= buffer.last().fix.elapsedNanos) return
        buffer += TrailFix(fix, motionState)
        if (buffer.size > MAX_BUFFERED) {
            // The newest one stays as the end of the line.
            val newest = buffer.last()
            val kept = bends(start, buffer.dropLast(1), newest.fix, MAX_BUFFERED / 2)
            buffer.clear()
            buffer += kept
            buffer += newest
        }
    }

    /**
     * The bends on the way to [end], the position of the heartbeat sent at [nowNs], oldest first.
     * The next stretch starts there. A position from after [end] is dropped: the heartbeat is dated
     * when it is sent, so it would be drawn in the wrong order. So is one less accurate than
     * [maxAccuracyM] (0 = no limit), like a heartbeat would be.
     */
    fun take(end: ReportedFix, nowNs: Long, maxAccuracyM: Int): List<TrailFix> {
        val between = buffer.filter {
            it.fix.elapsedNanos < end.elapsedNanos && (maxAccuracyM <= 0 || it.fix.accuracy <= maxAccuracyM)
        }
        val taken = bends(start, between, end, MAX_POINTS)
        buffer.clear()
        start = end
        coveredUntilNs = nowNs
        return taken
    }

    /** At most [limit] of [points]: those that show where the way from [from] to [to] bends. */
    private fun bends(from: ReportedFix?, points: List<TrailFix>, to: ReportedFix, limit: Int): List<TrailFix> {
        if (points.isEmpty()) return emptyList()
        // Without a start, the first position is one.
        val path = buildList {
            if (from != null) add(from)
            points.mapTo(this) { it.fix }
            add(to)
        }
        val skipped = if (from != null) 1 else 0
        var minOffsetM = MIN_OFFSET_M
        while (true) {
            val keep = bendIndices(path, minOffsetM)
            val kept = points.filterIndexed { i, _ -> keep[i + skipped] }
            if (kept.size <= limit) return kept
            minOffsetM *= 1.5
        }
    }

    private fun bendIndices(path: List<ReportedFix>, minOffsetM: Double): BooleanArray {
        val keep = BooleanArray(path.size)
        keep[0] = true
        keep[path.lastIndex] = true
        val open = ArrayDeque<IntRange>()
        open += 0..path.lastIndex
        while (open.isNotEmpty()) {
            val range = open.removeLast()
            var furthest = -1
            var most = 1.0
            for (i in range.first + 1 until range.last) {
                val offset = offsetM(path[i], path[range.first], path[range.last])
                val ratio = offset / maxOf(minOffsetM, path[i].accuracy.toDouble())
                if (ratio > most) {
                    most = ratio
                    furthest = i
                }
            }
            if (furthest < 0) continue
            keep[furthest] = true
            open += range.first..furthest
            open += furthest..range.last
        }
        return keep
    }

    /** How far [p] lies from the line between [a] and [b], on a flat map around [p]. */
    private fun offsetM(p: ReportedFix, a: ReportedFix, b: ReportedFix): Double {
        val metresPerLng = METRES_PER_DEGREE * cos(Math.toRadians(p.lat))
        val ax = GeoMath.normaliseLngDelta(a.lng - p.lng) * metresPerLng
        val ay = (a.lat - p.lat) * METRES_PER_DEGREE
        val dx = GeoMath.normaliseLngDelta(b.lng - a.lng) * metresPerLng
        val dy = (b.lat - a.lat) * METRES_PER_DEGREE
        val lengthSq = dx * dx + dy * dy
        // The nearest point of the line itself, not of its extension: people turn back.
        val t = if (lengthSq == 0.0) 0.0 else (-(ax * dx + ay * dy) / lengthSq).coerceIn(0.0, 1.0)
        return hypot(ax + t * dx, ay + t * dy)
    }
}

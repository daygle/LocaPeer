package com.locapeer.util

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Pure geodesic math shared by the geofence and proximity engines. */
object GeoMath {

    /** True for a finite WGS84 coordinate. Peer-supplied coordinates must pass this before they
     *  reach MapLibre, whose `LatLng` throws for NaN or out-of-range values. */
    fun isValidCoordinate(lat: Double, lng: Double): Boolean =
        lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0

    private const val EARTH_RADIUS_M = 6_371_000.0

    fun haversineMetres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).let { it * it }
        return EARTH_RADIUS_M * 2 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /**
     * Latitude offset by a north/south distance in metres (positive = north).
     * Used to place a geofence's label on its circle edge instead of its centre,
     * so stacked fences sharing a centre don't hide each other's labels.
     */
    fun offsetLatitude(lat: Double, metresNorth: Double): Double =
        (lat + Math.toDegrees(metresNorth / EARTH_RADIUS_M)).coerceIn(-90.0, 90.0)

    /**
     * Hysteresis membership test for a circular zone: once inside, a point only
     * counts as having left when it clears the radius plus the buffer. This stops
     * fix jitter at the boundary from flapping between inside and outside.
     */
    fun isInsideWithHysteresis(
        distanceM: Double,
        radiusM: Double,
        bufferM: Double,
        wasInside: Boolean
    ): Boolean = if (wasInside) distanceM <= radiusM + bufferM else distanceM <= radiusM

    /**
     * Whether a stored observation at [previousTimestampMs] may seed the inside/outside
     * state for the observation at [currentTimestampMs]. The seed must be strictly older -
     * a replayed or out-of-order beat describes an earlier moment and cannot say where the
     * person came from - and no more than [maxGapMs] older. Past that gap the alerting
     * pipeline was not running (a force-stopped app, a peer who went dark, a week of
     * backfill), so seeding from it would invent a transition nobody observed rather than
     * merely miss one.
     */
    fun canSeedFromPrevious(
        currentTimestampMs: Long,
        previousTimestampMs: Long,
        maxGapMs: Long
    ): Boolean =
        previousTimestampMs < currentTimestampMs &&
            currentTimestampMs - previousTimestampMs <= maxGapMs

    /**
     * Walking-speed allowance per second of peer-fix age. A peer who reported stationary
     * when that fix was taken may have started moving since, and a stationary sender only
     * checks in every few minutes, so waiting is itself evidence the position may have
     * changed.
     */
    private const val PEER_DRIFT_MPS = 1.5

    /**
     * How far a peer could have travelled in the [ageMs] since they sent a position.
     * [speedMps] covers a mover whose beats were delayed; the walking drift covers the gap
     * between "was stationary at the last report" and "is moving now", which no reported
     * value can reveal.
     */
    fun peerTravelM(speedMps: Double, ageMs: Long): Double =
        (PEER_DRIFT_MPS + speedMps.coerceAtLeast(0.0)) * (ageMs.coerceAtLeast(0L) / 1000.0)

    /**
     * Distance uncertainty for a proximity judgement: both accuracy circles, plus how far
     * the peer could have travelled since they sent their position ([peerFixAgeMs], see
     * [peerTravelM]).
     *
     * [peerPositionAgeMs] is how old that position already was when they sent it. Only a moving
     * device reports one, so it counts at the reported speed, or walking pace if that is higher.
     * [ownFixAgeMs] counts at our own reported speed: driving away from a contact, an own fix a
     * minute old is still beside them.
     */
    fun proximityUncertaintyM(
        ownAccuracyM: Double,
        peerAccuracyM: Double,
        peerSpeedMps: Double,
        peerFixAgeMs: Long,
        peerPositionAgeMs: Long = 0L,
        ownSpeedMps: Double = 0.0,
        ownFixAgeMs: Long = 0L
    ): Double =
        ownAccuracyM + peerAccuracyM +
            peerTravelM(peerSpeedMps, peerFixAgeMs) +
            maxOf(PEER_DRIFT_MPS, peerSpeedMps) * (peerPositionAgeMs.coerceAtLeast(0L) / 1000.0) +
            ownSpeedMps.coerceAtLeast(0.0) * (ownFixAgeMs.coerceAtLeast(0L) / 1000.0)

    // ── Polygon geofences ────────────────────────────────────────────────────
    // Rings are lists of (lat, lng) pairs. The first point is not repeated at the
    // end; every helper here closes the ring implicitly.

    private const val METRES_PER_DEGREE_LAT = 111_320.0

    /** Ray-cast in a plane centred on the ring, including across the antimeridian. */
    fun pointInRing(lat: Double, lng: Double, ring: List<Pair<Double, Double>>): Boolean =
        ring.size >= 3 && pointInRing(lat, lng, ring, ringCentroid(ring))

    private fun pointInRing(
        lat: Double, lng: Double, ring: List<Pair<Double, Double>>, centre: Pair<Double, Double>
    ): Boolean {
        val (cLat, cLng) = centre
        val metresPerDegLng = METRES_PER_DEGREE_LAT * cos(Math.toRadians(cLat))
        fun x(lngDeg: Double) = normaliseLngDelta(lngDeg - cLng) * metresPerDegLng
        fun y(latDeg: Double) = (latDeg - cLat) * METRES_PER_DEGREE_LAT
        val px = x(lng)
        val py = y(lat)
        var inside = false
        var j = ring.lastIndex
        for (i in ring.indices) {
            val xi = x(ring[i].second)
            val yi = y(ring[i].first)
            val xj = x(ring[j].second)
            val yj = y(ring[j].first)
            if ((yi > py) != (yj > py) &&
                px < (xj - xi) * (py - yi) / (yj - yi) + xi
            ) {
                inside = !inside
            }
            j = i
        }
        return inside
    }

    /** Longitude delta wrapped into [-180, 180), so positions either side of the antimeridian compare as neighbours. */
    internal fun normaliseLngDelta(delta: Double): Double =
        if (delta >= -180.0 && delta < 180.0) delta else ((delta + 540.0) % 360.0) - 180.0

    /**
     * Shortest distance in metres from ([lat], [lng]) to the ring's edges (0 when the
     * point lies on an edge). Projected to metres around the query point, so it stays
     * accurate at fence scale without a full geodesic segment solver.
     */
    fun distanceToRingMetres(lat: Double, lng: Double, ring: List<Pair<Double, Double>>): Double {
        if (ring.isEmpty()) return Double.POSITIVE_INFINITY
        if (ring.size == 1) return haversineMetres(lat, lng, ring[0].first, ring[0].second)
        val metresPerDegLng = METRES_PER_DEGREE_LAT * cos(Math.toRadians(lat))
        fun x(p: Pair<Double, Double>) = normaliseLngDelta(p.second - lng) * metresPerDegLng
        fun y(p: Pair<Double, Double>) = (p.first - lat) * METRES_PER_DEGREE_LAT
        var best = Double.POSITIVE_INFINITY
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            // Unwrap the second endpoint relative to the first. Wrapping each around
            // the query can draw a short edge through a point half a world away.
            val ax = x(a)
            val bx = ax + normaliseLngDelta(b.second - a.second) * metresPerDegLng
            best = minOf(best, originToSegmentMetres(ax, y(a), bx, y(b)))
        }
        return best
    }

    private fun originToSegmentMetres(ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared == 0.0) return sqrt(ax * ax + ay * ay)
        val t = (-(ax * dx + ay * dy) / lengthSquared).coerceIn(0.0, 1.0)
        val cx = ax + t * dx
        val cy = ay + t * dy
        return sqrt(cx * cx + cy * cy)
    }

    /**
     * Vertex-mean centroid with longitudes unwrapped around the first vertex, so a ring
     * straddling the antimeridian has its centroid near the ring instead of at lng 0.
     */
    fun ringCentroid(ring: List<Pair<Double, Double>>): Pair<Double, Double> {
        require(ring.isNotEmpty()) { "A ring needs at least one point" }
        val baseLng = ring.first().second
        var latSum = 0.0
        var deltaSum = 0.0
        for ((lat, lng) in ring) {
            latSum += lat
            deltaSum += normaliseLngDelta(lng - baseLng)
        }
        return latSum / ring.size to normaliseLngDelta(baseLng + deltaSum / ring.size)
    }

    /** Planar area in square metres, computed with the same local projection as containment. */
    fun ringAreaSquareMetres(ring: List<Pair<Double, Double>>): Double {
        if (ring.size < 3) return 0.0
        val (cLat, cLng) = ringCentroid(ring)
        val metresPerDegLng = METRES_PER_DEGREE_LAT * cos(Math.toRadians(cLat))
        fun x(p: Pair<Double, Double>) = normaliseLngDelta(p.second - cLng) * metresPerDegLng
        fun y(p: Pair<Double, Double>) = (p.first - cLat) * METRES_PER_DEGREE_LAT
        var twiceArea = 0.0
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            twiceArea += x(a) * y(b) - x(b) * y(a)
        }
        return abs(twiceArea) / 2.0
    }

    /**
     * Radius of the circle with the ring's area. Fence-size comparisons (the accuracy gate
     * and seeding) should use this rather than the bounding radius: a long thin polygon's
     * bounding radius badly overstates how big the area actually is.
     */
    fun ringEffectiveRadiusMetres(ring: List<Pair<Double, Double>>): Double {
        val area = ringAreaSquareMetres(ring)
        return if (area <= 0.0) 0.0 else sqrt(area / Math.PI)
    }

    /** Perimeter in metres along the ring's edges. */
    fun ringPerimeterMetres(ring: List<Pair<Double, Double>>): Double {
        if (ring.size < 2) return 0.0
        var total = 0.0
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            total += haversineMetres(a.first, a.second, b.first, b.second)
        }
        return total
    }

    /**
     * A label point inside the ring when possible: the best of a coarse grid of
     * candidate interior points, maximising distance to the nearest edge. Falls back to the
     * centroid for concave rings whose centroid is outside and whose grid finds nothing.
     */
    fun ringLabelPoint(ring: List<Pair<Double, Double>>): Pair<Double, Double> {
        if (ring.size < 3) return ringCentroid(ring)
        val centre = ringCentroid(ring)
        val (cLat, cLng) = centre
        val lats = ring.map { it.first }
        val lngOffsets = ring.map { normaliseLngDelta(it.second - cLng) }
        val minOffset = lngOffsets.min()
        val lngSpan = (lngOffsets.max() - minOffset).coerceAtLeast(1e-9)
        val minLat = lats.min()
        val latSpan = (lats.max() - minLat).coerceAtLeast(1e-9)
        var best: Pair<Double, Double>? = null
        var bestDistance = -1.0
        val steps = 12
        for (row in 0..steps) {
            val lat = minLat + latSpan * row / steps
            for (col in 0..steps) {
                val lng = normaliseLngDelta(cLng + minOffset + lngSpan * col / steps)
                if (!pointInRing(lat, lng, ring, centre)) continue
                val distance = distanceToRingMetres(lat, lng, ring)
                if (distance > bestDistance) {
                    bestDistance = distance
                    best = lat to lng
                }
            }
        }
        return best ?: (cLat to cLng)
    }

    /**
     * Indices of ring edges that cross another, non-adjacent edge: the pairs the editor
     * highlights while drawing. Empty for a valid ring.
     */
    fun crossingEdgeIndices(ring: List<Pair<Double, Double>>): Set<Int> {
        val n = ring.size
        if (n < 4) return emptySet()
        val vertices = unwrapRing(ring)
        val crossing = mutableSetOf<Int>()
        for (i in 0 until n) {
            val a1 = vertices[i]
            val a2 = vertices[(i + 1) % n]
            for (j in i + 1 until n) {
                if (j == i + 1 || (i == 0 && j == n - 1)) continue
                val b1 = vertices[j]
                val b2 = vertices[(j + 1) % n]
                if (segmentsCross(a1, a2, b1, b2)) {
                    crossing += i
                    crossing += j
                }
            }
        }
        return crossing
    }

    /** Greatest distance from [ring]'s centroid to any vertex: the circle that bounds it. */
    fun ringBoundingRadiusMetres(ring: List<Pair<Double, Double>>): Double {
        if (ring.isEmpty()) return 0.0
        val (lat, lng) = ringCentroid(ring)
        return ring.maxOf { haversineMetres(lat, lng, it.first, it.second) }
    }

    /**
     * Whether [ring] is a simple polygon the engine can evaluate: at least three
     * distinct points, all coordinates finite and in range, and no two non-adjacent
     * edges crossing (a bow-tie has no inside).
     */
    fun isRingSimple(ring: List<Pair<Double, Double>>): Boolean {
        if (ring.size < 3) return false
        if (ring.any { !isValidCoordinate(it.first, it.second) }) return false
        val vertices = unwrapRing(ring)
        // A triangle has no non-adjacent edges to test below.
        if (vertices.size == 3 && cross(vertices[0], vertices[1], vertices[2]) == 0.0) return false
        val n = ring.size
        for (i in ring.indices) {
            if (vertices[i] == vertices[(i + 1) % n]) return false
        }
        for (i in 0 until n) {
            val a1 = vertices[i]
            val a2 = vertices[(i + 1) % n]
            for (j in i + 1 until n) {
                // Adjacent edges share an endpoint by construction; only distinct
                // edges can cross.
                if (j == i + 1 || (i == 0 && j == n - 1)) continue
                val b1 = vertices[j]
                val b2 = vertices[(j + 1) % n]
                if (segmentsCross(a1, a2, b1, b2)) return false
            }
        }
        return true
    }

    /**
     * [ring] with at most [maxPoints] points, dropping those that change its outline least: always the
     * point whose triangle with its two neighbours is smallest (Visvalingam-Whyatt).
     */
    fun simplifyRing(ring: List<Pair<Double, Double>>, maxPoints: Int): List<Pair<Double, Double>> {
        val target = maxOf(maxPoints, 3)
        if (ring.size <= target) return ring
        val points = unwrapRing(ring)
        val before = IntArray(ring.size) { if (it == 0) ring.lastIndex else it - 1 }
        val after = IntArray(ring.size) { if (it == ring.lastIndex) 0 else it + 1 }
        fun triangle(i: Int) = abs(cross(points[before[i]], points[i], points[after[i]]))
        val area = DoubleArray(ring.size) { triangle(it) }
        val removed = BooleanArray(ring.size)
        val smallestFirst = PriorityQueue<Pair<Double, Int>>(ring.size, compareBy { it.first })
        for (i in ring.indices) smallestFirst += area[i] to i
        var left = ring.size
        while (left > target) {
            val (size, i) = smallestFirst.remove()
            // Left behind when a neighbour went and this point was queued again with its new triangle.
            if (removed[i] || size != area[i]) continue
            removed[i] = true
            left--
            after[before[i]] = after[i]
            before[after[i]] = before[i]
            for (j in intArrayOf(before[i], after[i])) {
                area[j] = triangle(j)
                smallestFirst += area[j] to j
            }
        }
        return ring.filterIndexed { i, _ -> !removed[i] }
    }

    private fun unwrapRing(ring: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val base = ring.first().second
        if (ring.all { abs(it.second - base) < 180.0 }) return ring
        return ring.map { (lat, lng) -> lat to normaliseLngDelta(lng - base) }
    }

    private fun cross(o: Pair<Double, Double>, p: Pair<Double, Double>, q: Pair<Double, Double>): Double =
        (p.second - o.second) * (q.first - o.first) - (p.first - o.first) * (q.second - o.second)

    private fun segmentsCross(
        a1: Pair<Double, Double>, a2: Pair<Double, Double>,
        b1: Pair<Double, Double>, b2: Pair<Double, Double>
    ): Boolean {
        fun onSegment(p: Pair<Double, Double>, q: Pair<Double, Double>, r: Pair<Double, Double>): Boolean =
            r.first in minOf(p.first, q.first)..maxOf(p.first, q.first) &&
                r.second in minOf(p.second, q.second)..maxOf(p.second, q.second)

        val d1 = cross(b1, b2, a1)
        val d2 = cross(b1, b2, a2)
        val d3 = cross(a1, a2, b1)
        val d4 = cross(a1, a2, b2)
        if (((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) &&
            ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))
        ) return true
        // Collinear/touching cases count as crossing: a pinched ring is not a usable area.
        if (d1 == 0.0 && onSegment(b1, b2, a1)) return true
        if (d2 == 0.0 && onSegment(b1, b2, a2)) return true
        if (d3 == 0.0 && onSegment(a1, a2, b1)) return true
        if (d4 == 0.0 && onSegment(a1, a2, b2)) return true
        return false
    }
}

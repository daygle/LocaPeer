package com.locapeer.proximity

import com.locapeer.util.GeoMath

// A passive (lastLocation) fix older than this is refreshed with one bounded active
// fetch before proximity is judged on it; see ProximityEngine.getFreshOwnLocation.
internal const val OWN_FIX_STALE_MS = 60_000L
// Reuse a freshly fetched own position for this long before fetching again (cost
// guard when several peers' heartbeats land in the same moment).
internal const val OWN_FIX_CACHE_MS = 30_000L

/** After a fetch finds no usable fix, callers within this window skip their own fetch. */
internal const val OWN_FIX_FAILURE_BACKOFF_MS = 30_000L
// The oldest own fix still usable for a proximity judgement: the passive window plus
// one cache reuse. Anything older measures where we *used to be* - a drive to the
// meeting could read as "outside", re-arm the alert, and then ring the same visit a
// second time when a fresh fix landed - so such a beat is skipped rather than judged.
internal const val MAX_OWN_FIX_AGE_MS = OWN_FIX_STALE_MS + OWN_FIX_CACHE_MS

/**
 * How long an imprecise own fix is put up with after an active fetch gave nothing better. Longer than
 * [OWN_FIX_FAILURE_BACKOFF_MS]: with only a coarse location available (or permitted) every contact's
 * position would otherwise cost another fetch.
 */
internal const val OWN_FIX_REFINE_INTERVAL_MS = 5 * 60_000L

/**
 * Whether an own fix is precise enough to judge a contact [distanceMetres] from it. Half the radius
 * leaves the other half for how imprecise the contact's position is. Far away from them any fix will
 * do: a better one costs power and could only say the same.
 */
internal fun isOwnFixPreciseEnough(
    ownAccuracyM: Double,
    peerAccuracyM: Double,
    distanceMetres: Double,
    radiusMetres: Double
): Boolean = ownAccuracyM <= radiusMetres / 2 ||
    distanceMetres - radiusMetres > 2 * (ownAccuracyM + peerAccuracyM)

/** Whether an own fix of this age (negative on clock skew) can still judge proximity. */
internal fun isOwnFixFresh(fixAgeMs: Long): Boolean = fixAgeMs <= MAX_OWN_FIX_AGE_MS

/**
 * Per-peer proximity state the engine keeps between evaluations. Persisted so a
 * process restart can't re-arm an alert that already fired.
 */
data class ProximityPeerState(
    val nearby: Boolean,
    val lastNotifiedAtMs: Long
)

internal fun encodeProximityPeerState(state: ProximityPeerState): String =
    "${if (state.nearby) 1 else 0}:${state.lastNotifiedAtMs}"

/** Null for absent or unrecognised values, so an old/foreign format only re-seeds. */
internal fun decodeProximityPeerState(raw: String?): ProximityPeerState? {
    if (raw.isNullOrBlank()) return null
    val parts = raw.split(':')
    if (parts.size != 2) return null
    val nearby = when (parts[0]) {
        "1" -> true
        "0" -> false
        else -> return null
    }
    val lastNotifiedAtMs = parts[1].toLongOrNull() ?: return null
    return ProximityPeerState(nearby, lastNotifiedAtMs)
}

/**
 * One proximity evaluation's outcome.
 *
 * [nearby] is the peer's new inside state, or null when this reading can't decide
 * (the fix uncertainty spans the radius) and the previous state must be kept.
 */
internal data class ProximityDecision(
    val nearby: Boolean?,
    val notify: Boolean,
    val notifiedAtMs: Long
)

/**
 * Whether the previous alert still holds its cooldown back. A stamp in the future means the
 * device clock moved back after that alert: the elapsed time is negative, and counting that as
 * "less than the cooldown" would silence every later arrival until the wall clock caught up -
 * an hour-long jump silences an hour of alerts. Only a real elapsed span suppresses, so one odd
 * stamp costs at most one cooldown. Zero (never alerted) and negative (corrupt) stamps are no
 * cooldown at all.
 */
internal fun isCoolingDown(nowMs: Long, lastNotifiedAtMs: Long, cooldownMs: Long): Boolean {
    if (lastNotifiedAtMs <= 0L) return false
    val elapsed = nowMs - lastNotifiedAtMs
    return elapsed >= 0L && elapsed < cooldownMs
}

/**
 * Pure proximity state machine, split out of [ProximityEngine] so the entry, exit and
 * seed paths can be exercised without Android location or notification services.
 *
 * Alerts fire on the outside→inside transition only. Leaving re-arms the alert (the
 * new state is outside), so a peer who stays nearby rings once, not once per cooldown.
 */
internal object ProximityDecisionPolicy {

    /** Minimum hysteresis buffer past the alert radius before the peer counts as gone. */
    internal const val MIN_EXIT_BUFFER_M = 100.0

    /**
     * [travelMetres] is how far the peer could have moved while this reading was on its way to
     * us (already part of [uncertaintyMetres]).
     */
    fun decide(
        distanceMetres: Double,
        radiusMetres: Double,
        uncertaintyMetres: Double,
        wasNearby: Boolean?,
        announce: Boolean,
        lastNotifiedAtMs: Long,
        nowMs: Long,
        cooldownMs: Long,
        scheduleActive: Boolean,
        travelMetres: Double = 0.0
    ): ProximityDecision {
        // Nobody watched the peer while the alert was off, so a "nearby" from before says nothing
        // about the visit to announce: a peer just past the radius would be reported as nearby,
        // and so would one whose position can't be told.
        val wasInside = wasNearby == true && !announce

        // Hysteresis: a peer who is already inside stays inside through the buffer,
        // so a fix jittering around the boundary neither leaves nor re-alerts.
        val buffer = maxOf(MIN_EXIT_BUFFER_M, uncertaintyMetres)
        val inside = GeoMath.isInsideWithHysteresis(distanceMetres, radiusMetres, buffer, wasInside)

        // Uncertainty wider than the radius can't confirm a NEW entry - but it can
        // still retire a stale inside state, and a reading that is provably inside
        // even at full uncertainty must alert instead of being dropped.
        if (inside && !wasInside &&
            uncertaintyMetres > radiusMetres &&
            distanceMetres + uncertaintyMetres > radiusMetres
        ) return ProximityDecision(nearby = null, notify = false, notifiedAtMs = lastNotifiedAtMs)

        // A late reading must show the peer is near now, not that they were when it was sent.
        // The rule above lets the uncertainty grow to the whole radius, so with a large radius
        // a position from minutes ago would still ring after the peer had gone.
        if (inside && !wasInside && distanceMetres + travelMetres > radiusMetres) {
            return ProximityDecision(nearby = null, notify = false, notifiedAtMs = lastNotifiedAtMs)
        }

        // Nor can a first look within the uncertainty of the radius say that the peer is away: they may
        // have been near all along, and the next reading would be reported as an arrival.
        if ((wasNearby == null || announce) && !inside && distanceMetres - uncertaintyMetres <= radiusMetres) {
            return ProximityDecision(nearby = null, notify = false, notifiedAtMs = lastNotifiedAtMs)
        }

        // First observation for a peer with no stored state: seed only. Someone who
        // was already nearby shouldn't re-alert every time the process starts.
        if (wasNearby == null && !announce) {
            return ProximityDecision(nearby = inside, notify = false, notifiedAtMs = lastNotifiedAtMs)
        }

        // Only an arrival can notify; staying inside or leaving is silent. Re-enabling
        // an alert (announce) reports the visit that is already in progress.
        val arrival = inside && !wasInside
        if (!arrival || !scheduleActive || isCoolingDown(nowMs, lastNotifiedAtMs, cooldownMs)) {
            return ProximityDecision(nearby = inside, notify = false, notifiedAtMs = lastNotifiedAtMs)
        }

        return ProximityDecision(nearby = inside, notify = true, notifiedAtMs = nowMs)
    }
}

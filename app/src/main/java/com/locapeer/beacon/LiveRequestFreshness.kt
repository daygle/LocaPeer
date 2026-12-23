package com.locapeer.beacon

import kotlin.math.abs

/**
 * Tells a live-view request sent just now from an old one a relay delivers late.
 *
 * Usually the sender's time is enough: it is within [CLOCK_TOLERANCE_MS] of ours. When the two
 * clocks disagree by more, the spacing decides instead: a contact who is watching asks again every
 * [LIVE_VIEW_RESEND_MS], so their requests arrive as far apart as they were sent, while requests
 * held by a relay arrive together. Such a contact goes live with their second request.
 */
internal class LiveRequestFreshness {
    private class Request(val sentAtMs: Long, val arrivedAtMs: Long)

    private val latest = HashMap<String, Request>()

    /** [nowMs] is this device's wall clock, [elapsedMs] its monotonic clock. */
    @Synchronized
    fun isFresh(viewer: String, sentAtMs: Long, nowMs: Long, elapsedMs: Long): Boolean {
        val clocksAgree = abs(nowMs - sentAtMs) <= CLOCK_TOLERANCE_MS
        val previous = latest[viewer]
        val arrivedApart = elapsedMs - (previous?.arrivedAtMs ?: 0L)
        // An older request arriving late must not replace the newest one. After a pause it may: the
        // sender's clock could have been set back.
        if (previous == null || sentAtMs > previous.sentAtMs || arrivedApart > MAX_SPACING_MS) {
            latest[viewer] = Request(sentAtMs, elapsedMs)
        }
        if (clocksAgree) return true
        if (previous == null) return false
        val sentApart = sentAtMs - previous.sentAtMs
        return arrivedApart in MIN_SPACING_MS..MAX_SPACING_MS && abs(arrivedApart - sentApart) <= SPACING_TOLERANCE_MS
    }

    private companion object {
        const val CLOCK_TOLERANCE_MS = 60_000L
        const val MIN_SPACING_MS = LIVE_VIEW_RESEND_MS / 2
        const val MAX_SPACING_MS = LIVE_VIEW_RESEND_MS * 3
        const val SPACING_TOLERANCE_MS = LIVE_VIEW_RESEND_MS / 2 - 1
    }
}

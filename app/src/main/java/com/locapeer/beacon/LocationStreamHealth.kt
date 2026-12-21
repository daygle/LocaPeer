package com.locapeer.beacon

/**
 * Main-thread watchdog for the continuous location subscription. All times use
 * elapsedRealtime. A request being accepted does not mean any readings arrived.
 */
internal class LocationStreamHealth {
    private var generation = 0L
    /** When the current silence window started: the last fresh fix, or the request that
     *  began watching. Null while not watching. */
    private var base: Long? = null
    /** An earlier deadline set by a failed request's retry backoff, if any. */
    private var retryDeadline: Long? = null
    private var retryMs = FIRST_RETRY_MS
    private var lastEvidenceMs: Long? = null
    /** How long a healthy stream may go without a fix, for the current request. */
    private var silenceMs = SILENCE_MS

    private val deadline: Long?
        get() = base?.let { minOf(it + silenceMs, retryDeadline ?: Long.MAX_VALUE) }

    /**
     * A location request was (re)issued that delivers fixes at most [deliveryGapMs] apart
     * (its interval, or its batching delay when longer). The silence window grows with it,
     * so a slow but healthy stream - the low-battery poll - is not renewed mid-interval.
     */
    fun requested(nowMs: Long, deliveryGapMs: Long = 0L): Long {
        silenceMs = maxOf(SILENCE_MS, deliveryGapMs + DELIVERY_MARGIN_MS)
        // Reconfiguring the power profile must not postpone recovery indefinitely, so the
        // window keeps counting from the last evidence (or the first request), not from now.
        if (base == null) base = nowMs
        return ++generation
    }

    fun failed(request: Long, nowMs: Long): Boolean {
        if (generation != request || base == null) return false
        retryDeadline = minOf(retryDeadline ?: Long.MAX_VALUE, nowMs + retryMs)
        retryMs = (retryMs * 2).coerceAtMost(SILENCE_MS)
        return true
    }

    fun observed(fixMs: Long, nowMs: Long) {
        if (base == null || nowMs - fixMs !in 0L until silenceMs) return
        if (fixMs <= (lastEvidenceMs ?: -1L)) return
        lastEvidenceMs = fixMs
        base = fixMs
        retryDeadline = null
        retryMs = FIRST_RETRY_MS
    }

    fun delayMs(nowMs: Long): Long? = deadline?.let { (it - nowMs).coerceAtLeast(0L) }

    fun recoverIfDue(nowMs: Long): Boolean {
        if (delayMs(nowMs) != 0L) return false
        base = nowMs
        retryDeadline = null
        return true
    }

    fun stop() {
        generation++
        base = null
        retryDeadline = null
        lastEvidenceMs = null
        retryMs = FIRST_RETRY_MS
    }

    private companion object {
        // Floor of the silence window: longer than every normal location batch except the
        // low-battery poll, which widens the window through [requested].
        const val SILENCE_MS = 5 * 60_000L
        // How late past its delivery gap a fix may land before the stream counts as stalled.
        const val DELIVERY_MARGIN_MS = 2 * 60_000L
        const val FIRST_RETRY_MS = 30_000L
    }
}

package com.locapeer.beacon

/**
 * Main-thread watchdog for the continuous location subscription. All times use
 * elapsedRealtime. A request being accepted does not mean any readings arrived.
 */
internal class LocationStreamHealth {
    private var generation = 0L
    private var deadline: Long? = null
    private var retryMs = FIRST_RETRY_MS
    private var lastEvidenceMs: Long? = null

    fun requested(nowMs: Long): Long {
        // Reconfiguring the power profile must not postpone recovery indefinitely.
        if (deadline == null) deadline = nowMs + SILENCE_MS
        return ++generation
    }

    fun failed(request: Long, nowMs: Long): Boolean {
        if (generation != request || deadline == null) return false
        deadline = minOf(checkNotNull(deadline), nowMs + retryMs)
        retryMs = (retryMs * 2).coerceAtMost(SILENCE_MS)
        return true
    }

    fun observed(fixMs: Long, nowMs: Long) {
        if (deadline == null || nowMs - fixMs !in 0L until SILENCE_MS) return
        if (fixMs <= (lastEvidenceMs ?: -1L)) return
        lastEvidenceMs = fixMs
        deadline = fixMs + SILENCE_MS
        retryMs = FIRST_RETRY_MS
    }

    fun delayMs(nowMs: Long): Long? = deadline?.let { (it - nowMs).coerceAtLeast(0L) }

    fun recoverIfDue(nowMs: Long): Boolean {
        if (delayMs(nowMs) != 0L) return false
        deadline = nowMs + SILENCE_MS
        return true
    }

    fun stop() {
        generation++
        deadline = null
        lastEvidenceMs = null
        retryMs = FIRST_RETRY_MS
    }

    private companion object {
        // Longer than the longest normal location batch (four minutes on low battery).
        const val SILENCE_MS = 5 * 60_000L
        const val FIRST_RETRY_MS = 30_000L
    }
}

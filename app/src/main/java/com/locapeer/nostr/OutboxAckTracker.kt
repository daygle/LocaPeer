package com.locapeer.nostr

/** The slowest upload allowed for, and the longest time allowed; see [OutboxAckTracker.sendTimeMs]. */
private const val SLOW_UPLOAD_BYTES_PER_SECOND = 2 * 1024L
private const val MAX_SEND_TIME_MS = 10 * 60_000L
/** How often one connection sends a row again by itself. Every try stores another copy on a relay
 *  that takes events but never sends an `OK`. */
internal const val MAX_UNANSWERED_RETRIES = 3

/**
 * Tracks queueable events handed to one relay's socket until the relay answers with an
 * `OK` (NIP-01). `WebSocket.send` returning true only means OkHttp buffered the frame, so a
 * drop before it reaches the relay would otherwise silently lose the event.
 *
 * An entry is resolved by [acknowledged]; on a socket close, [drainOnClose] hands back the
 * entries still awaiting an answer so the caller can keep (or re-create) their outbox rows.
 * An answer for a later event does not prove the relay stored an earlier one, so durable rows
 * (entries with [InFlight.pendingRowId] set) are never expired by [expire]: their outbox row stays
 * available for retry until [releaseTimedOutRows] releases its reservation, an `OK` resolves it,
 * or [drainOnClose] ends its socket. Live sends have no stored row to retry, so a live entry older
 * than [ackTimeoutMs] is treated as delivered and returned by [expire] for cleanup once the relay
 * [answered] something sent after it: a dead connection swallows events in silence.
 *
 * Thread-safe: called from OkHttp callback threads and publishing coroutines.
 */
internal class OutboxAckTracker(private val ackTimeoutMs: Long) {

    /** [pendingRowId] is the outbox row the event was flushed from, or null for a live send.
     *  [eventId] is the id the relay answers for (the gift wrap's); [innerId] is the app event's
     *  own id inside it, and [message] the frame the outbox keeps for that event. [bytes] is the
     *  size of the frame that was sent, and [arrivesByMs] when even a very slow link has delivered
     *  it. */
    data class InFlight(
        val eventId: String,
        val message: String,
        val pendingRowId: Long?,
        val sentAtMs: Long,
        val innerId: String = eventId,
        val bytes: Int = message.length,
        val arrivesByMs: Long = sentAtMs,
    )

    private val inFlight = LinkedHashMap<String, InFlight>()
    private var answeredUpToMs = Long.MIN_VALUE
    /** How many sends of each outbox row timed out on this connection. */
    private val timeouts = HashMap<Long, Int>()
    /** Rows whose last send timed out and that were not sent again since. */
    private val unansweredRows = HashSet<Long>()

    /** The relay answered something sent at [sentAtMs], so all that was sent before it arrived too. */
    @Synchronized
    fun answered(sentAtMs: Long) {
        answeredUpToMs = maxOf(answeredUpToMs, sentAtMs)
    }

    @Synchronized
    fun sent(
        eventId: String, message: String, pendingRowId: Long?, nowMs: Long, innerId: String = eventId,
        bytes: Int = message.length
    ) {
        // It waits behind the events already on their way.
        val arrivesByMs = nowMs + sendTimeMs(extraBytes = bytes)
        inFlight[eventId] = InFlight(eventId, message, pendingRowId, nowMs, innerId, bytes, arrivesByMs)
        pendingRowId?.let(unansweredRows::remove)
    }

    /**
     * How long the unanswered events may still take to leave on a very slow link. Anything sent
     * now waits behind them, and nothing tells how far they got: the system takes a whole photo
     * into its send buffer at once.
     */
    @Synchronized
    fun sendTimeMs(extraBytes: Int = 0): Long {
        val bytes = extraBytes + inFlight.values.sumOf { it.bytes.toLong() }
        return minOf(MAX_SEND_TIME_MS, bytes * 1_000L / SLOW_UPLOAD_BYTES_PER_SECOND)
    }

    /** Events sent and still awaiting the relay's answer. */
    @Synchronized
    fun inFlightCount(): Int = inFlight.size

    /** Whether the app event [innerId] was sent and still awaits an answer. */
    @Synchronized
    fun isAwaiting(innerId: String): Boolean = inFlight.values.any { it.innerId == innerId }

    @Synchronized
    fun isRowInFlight(pendingRowId: Long): Boolean = inFlight.values.any { it.pendingRowId == pendingRowId }

    /** The relay answered for [eventId]; returns the entry it resolves, if still tracked. */
    @Synchronized
    fun acknowledged(eventId: String): InFlight? = inFlight.remove(eventId)?.also { entry ->
        entry.pendingRowId?.let(timeouts::remove)
    }

    /** A flush retries timed-out durable rows. Live sends have no row to retry. One that may still
     *  be on its way is not timed out: sending a photo twice makes a slow link slower. */
    @Synchronized
    fun releaseTimedOutRows(nowMs: Long) {
        val entries = inFlight.values.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val row = entry.pendingRowId ?: continue
            if (nowMs - entry.arrivesByMs < ackTimeoutMs) continue
            entries.remove()
            timeouts[row] = (timeouts[row] ?: 0) + 1
            unansweredRows += row
        }
    }

    private fun usedUpRetries(row: Long): Boolean = (timeouts[row] ?: 0) > MAX_UNANSWERED_RETRIES

    /** Whether a flush must leave this row alone: its answer may still come, or it was sent again
     *  [MAX_UNANSWERED_RETRIES] times on this connection without one. */
    @Synchronized
    fun holdsRow(pendingRowId: Long): Boolean = isRowInFlight(pendingRowId) || usedUpRetries(pendingRowId)

    /** Lets every row be sent again, as on a new connection. */
    @Synchronized
    fun resetRetries() = timeouts.clear()

    /** Releases timed-out rows and returns whether a flush should send any of them again now. Each
     *  timeout is reported once. */
    @Synchronized
    fun takeUnansweredRows(nowMs: Long): Boolean {
        releaseTimedOutRows(nowMs)
        val due = unansweredRows.any { !usedUpRetries(it) }
        unansweredRows.clear()
        return due
    }

    /**
     * Removes and returns timed-out live sends (entries with no durable outbox row) that arrived but
     * got no `OK` within [ackTimeoutMs]. Durable rows are never returned: an answer for a different
     * event does not prove this one was stored, so its row must stay available for retry.
     */
    @Synchronized
    fun expire(nowMs: Long): List<InFlight> {
        val expired = inFlight.values.filter {
            it.pendingRowId == null && nowMs - it.sentAtMs >= ackTimeoutMs && it.sentAtMs < answeredUpToMs
        }
        expired.forEach { inFlight.remove(it.eventId) }
        return expired
    }

    /** The socket closed: returns every unanswered entry and forgets them. */
    @Synchronized
    fun drainOnClose(): List<InFlight> {
        val all = inFlight.values.toList()
        inFlight.clear()
        timeouts.clear()
        unansweredRows.clear()
        return all
    }

    companion object {
        /**
         * Whether an `OK false` [message] means the relay will never take this event, so retrying
         * is pointless. NIP-01 prefixes: `duplicate:` (already stored, i.e. delivered) and
         * `invalid:`/`blocked:`/`pow:`/`restricted:` are final; `rate-limited:`, `error:` and
         * anything unrecognised are treated as transient and retried later.
         */
        fun isFinalRejection(message: String): Boolean {
            val prefix = message.substringBefore(':', missingDelimiterValue = "").trim().lowercase()
            return prefix in FINAL_REJECTION_PREFIXES
        }

        /** Whether an `OK false` [message] says the relay already stores the event. */
        fun isDuplicate(message: String): Boolean =
            message.substringBefore(':', missingDelimiterValue = "").trim().lowercase() == "duplicate"

        /** NIP-01 `OK false` prefixes that mean the relay will never accept this event. */
        private val FINAL_REJECTION_PREFIXES =
            setOf("duplicate", "invalid", "blocked", "pow", "restricted")
    }
}

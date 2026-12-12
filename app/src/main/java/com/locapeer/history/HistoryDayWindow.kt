package com.locapeer.history

/** Length of a nominal local day. A DST day is 23 h or 25 h, so this is only an offset scale. */
internal const val DAY_MS = 24L * 60 * 60 * 1000

/** Offset of the last millisecond of a local day: "the whole day", as the time pickers mean it. */
internal const val OPEN_END_OFFSET_MS = DAY_MS - 1

/**
 * The window of the selected day that the history view queries, and the rule the two time
 * pickers use to keep it valid.
 *
 * The end is exclusive. A window whose start is at or after its end matches nothing, and the
 * screen then reads "There are no recorded pings for this day or time range" - a false claim
 * about a day that has plenty - which is what happened when a user picked a start later than
 * the end still set to the default.
 */
internal object HistoryDayWindow {

    /**
     * [from, to) for the query. The caller passes the real day end, taken from the next local
     * midnight, so a 23 h or 25 h day is honoured; the offsets are clamped into it.
     */
    fun bounds(
        dayStart: Long,
        dayEnd: Long,
        startOffsetMs: Long,
        endOffsetMs: Long,
    ): Pair<Long, Long> {
        val from = (dayStart + startOffsetMs).coerceIn(dayStart, dayEnd)
        // The open end means "to the end of the day", which a 25 h day cannot express as a
        // fixed offset from midnight.
        val to = if (endOffsetMs >= OPEN_END_OFFSET_MS) dayEnd
                 else (dayStart + endOffsetMs + 1).coerceIn(from, dayEnd)
        return from to to
    }

    /** Offsets after a new start is picked: an end at or before it moves to the end of the day. */
    fun withStart(startOffsetMs: Long, endOffsetMs: Long): Pair<Long, Long> =
        if (startOffsetMs < endOffsetMs) startOffsetMs to endOffsetMs
        else startOffsetMs to OPEN_END_OFFSET_MS

    /**
     * Offsets after a new end is picked. Midnight reads as "until the end of the day", and a
     * start at or after the picked end moves to the start of the day, so neither pick can leave
     * an impossible window behind.
     */
    fun withEnd(startOffsetMs: Long, endOffsetMs: Long): Pair<Long, Long> {
        val end = if (endOffsetMs <= 0L) OPEN_END_OFFSET_MS else endOffsetMs
        return if (end > startOffsetMs) startOffsetMs to end else 0L to end
    }
}

package com.locapeer.history

import java.time.Instant
import java.time.ZoneId

/** Minutes on a nominal day's wall clock. A DST day is 23 h or 25 h of elapsed time, not less. */
internal const val MINUTES_PER_DAY = 24 * 60

/**
 * The history time window, held as local wall-clock minutes of the selected day.
 *
 * The pickers choose clock times, so the bounds are resolved against the day's date and zone.
 * Elapsed-offset arithmetic breaks at a DST change: on a 23 h spring-forward day, 23:30 is
 * 22.5 h after midnight, and adding 23.5 h lands past the next midnight and empties the window
 * for a time that exists.
 */
internal object HistoryDayWindow {

    /**
     * [minuteOfDay] on the day that starts at [dayStartMs], in [zone]. A minute inside a
     * spring-forward gap resolves to the first instant after the gap; an ambiguous fall-back
     * minute resolves to its first occurrence.
     */
    fun atLocalMinute(dayStartMs: Long, minuteOfDay: Int, zone: ZoneId): Long {
        val minute = minuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val date = Instant.ofEpochMilli(dayStartMs).atZone(zone).toLocalDate()
        val local = date.atTime(minute / 60, minute % 60)
        // A skipped time has no offset. atZone() would then move it later by the whole gap
        // (02:30 becomes 03:30), which lands past a close end (03:15) and empties the window.
        val rules = zone.rules
        val gap = if (rules.getValidOffsets(local).isEmpty()) rules.getTransition(local) else null
        return (gap?.instant ?: local.atZone(zone).toInstant()).toEpochMilli()
    }

    /**
     * [from, to) for the query. [MINUTES_PER_DAY] as the end means "to the end of the day", so
     * the caller's real day end (the next local midnight) is used.
     */
    fun bounds(
        dayStartMs: Long,
        dayEndMs: Long,
        startMinute: Int,
        endMinute: Int,
        zone: ZoneId,
    ): Pair<Long, Long> {
        val from = atLocalMinute(dayStartMs, startMinute, zone).coerceIn(dayStartMs, dayEndMs)
        val to = if (endMinute >= MINUTES_PER_DAY) dayEndMs
                 else atLocalMinute(dayStartMs, endMinute, zone) + 1
        return from to to.coerceIn(from, dayEndMs)
    }

    /** Wall-clock minutes after a new start is picked: an end at or before it moves to the day's end. */
    fun withStart(startMinute: Int, endMinute: Int): Pair<Int, Int> =
        if (startMinute < endMinute) startMinute to endMinute
        else startMinute to MINUTES_PER_DAY

    /**
     * Wall-clock minutes after a new end is picked. Midnight reads as "to the end of the day",
     * and a start at or after the picked end moves to midnight, so neither pick can leave an
     * impossible window behind.
     */
    fun withEnd(startMinute: Int, endMinute: Int): Pair<Int, Int> {
        val end = if (endMinute <= 0) MINUTES_PER_DAY else endMinute
        return if (end > startMinute) startMinute to end else 0 to end
    }
}

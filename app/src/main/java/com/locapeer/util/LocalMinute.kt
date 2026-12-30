package com.locapeer.util

import java.time.LocalDate
import java.time.ZoneId

/**
 * Every instant of wall-clock [minuteOfDay] on this date in [zone], earliest first. A minute
 * inside a spring-forward gap resolves to the first instant after the gap; an ambiguous
 * fall-back minute has both of its occurrences.
 */
internal fun LocalDate.epochMsAtMinuteOccurrences(minuteOfDay: Int, zone: ZoneId): List<Long> {
    val local = atTime(minuteOfDay / 60, minuteOfDay % 60)
    val rules = zone.rules
    val offsets = rules.getValidOffsets(local)
    // A skipped time has no offset. atZone() would then move it later by the whole gap
    // (02:30 becomes 03:30), past times that do exist (03:15).
    if (offsets.isEmpty()) {
        val gap = rules.getTransition(local)
        return listOf((gap?.instant ?: local.atZone(zone).toInstant()).toEpochMilli())
    }
    return offsets.map { local.toInstant(it).toEpochMilli() }.sorted()
}

/**
 * The first instant of wall-clock [minuteOfDay] on this date in [zone]. A minute inside a
 * spring-forward gap resolves to the first instant after the gap; an ambiguous fall-back minute
 * resolves to its first occurrence.
 */
internal fun LocalDate.epochMsAtMinute(minuteOfDay: Int, zone: ZoneId): Long =
    epochMsAtMinuteOccurrences(minuteOfDay, zone).first()

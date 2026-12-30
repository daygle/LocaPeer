package com.locapeer.util

import java.time.LocalDate
import java.time.ZoneId

/**
 * The instant of wall-clock [minuteOfDay] on this date in [zone]. A minute inside a spring-forward
 * gap resolves to the first instant after the gap; an ambiguous fall-back minute resolves to its
 * first occurrence.
 */
internal fun LocalDate.epochMsAtMinute(minuteOfDay: Int, zone: ZoneId): Long {
    val local = atTime(minuteOfDay / 60, minuteOfDay % 60)
    // A skipped time has no offset. atZone() would then move it later by the whole gap
    // (02:30 becomes 03:30), past times that do exist (03:15).
    val rules = zone.rules
    val gap = if (rules.getValidOffsets(local).isEmpty()) rules.getTransition(local) else null
    return (gap?.instant ?: local.atZone(zone).toInstant()).toEpochMilli()
}

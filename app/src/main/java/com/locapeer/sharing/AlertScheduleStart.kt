package com.locapeer.sharing

import com.locapeer.util.epochMsAtMinuteOccurrences
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * When the running time window of an alert's [rules] began, or null when none is running or the
 * alert is never off. Windows that follow each other without a gap count as one.
 */
internal fun currentWindowStartMs(rules: List<ScheduleRule>, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
    fun activeAt(epochMs: Long): Boolean {
        val local = Instant.ofEpochMilli(epochMs).atZone(zone)
        return SharingSchedule.isActive(rules, local.dayOfWeek.value - 1, local.hour * 60 + local.minute)
    }
    if (rules.isEmpty() || !activeAt(nowMs)) return null
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    // A window opens at a rule start. It can also open when a fall-back transition moves the
    // wall clock back into a window that had already closed, with no start minute at that instant.
    val ruleStarts = (0L..7L).flatMap { daysAgo ->
        val date = today.minusDays(daysAgo)
        rules.filter { it.days and (1 shl (date.dayOfWeek.value - 1)) != 0 }
            .flatMap { date.epochMsAtMinuteOccurrences(it.startMinute, zone) }
    }
    val transitions = buildList {
        var transition = zone.rules.nextTransition(today.minusDays(8).atStartOfDay(zone).toInstant())
        while (transition != null && transition.instant.toEpochMilli() <= nowMs) {
            add(transition.instant.toEpochMilli())
            transition = zone.rules.nextTransition(transition.instant)
        }
    }
    // Keep only instants that changed the state from inactive to active; the latest is the start.
    return (ruleStarts + transitions)
        .filter { it <= nowMs && !activeAt(it - 1L) }
        .maxOrNull()
}

/**
 * For alerts that also report a contact who is already there when the schedule starts: remembers
 * when each contact's position was last judged for an alert, so that the first position judged after
 * the start can be told from the ones that follow.
 */
internal class AlertScheduleStart {
    private val judgedAt = ConcurrentHashMap<String, Long>()

    /**
     * Call for every position, before [isDue]. After a restart nothing is known of earlier ones; the
     * contact's last position before this one, sent at [previousSentAtMs], stands in for them.
     * Without that this is a first look at the contact, which never reports a visit in progress.
     */
    fun watch(key: String, previousSentAtMs: Long?, nowMs: Long) {
        judgedAt.putIfAbsent(key, minOf(previousSentAtMs ?: nowMs, nowMs))
    }

    /** Whether nothing has been judged since the running window of [rules] began. */
    fun isDue(key: String, rules: List<ScheduleRule>, nowMs: Long): Boolean {
        val judged = judgedAt[key] ?: return false
        val start = currentWindowStartMs(rules, nowMs) ?: return false
        return judged < start
    }

    /** A position decided whether the contact is there. One that couldn't tell must not count. */
    fun judged(key: String, nowMs: Long) {
        judgedAt[key] = nowMs
    }

    fun forgetIf(forget: (String) -> Boolean) {
        judgedAt.keys.removeIf(forget)
    }
}

package com.locapeer.sharing

import com.locapeer.util.AppLocale
import com.locapeer.util.DisplayFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Calendar

object SharingSchedule {

    /**
     * Localized short weekday labels, Monday-first to match the rule matcher's day
     * indexing. Read from the platform's locale data for the app language (not the system
     * one, which differs on Android 8-12) so day names follow the user's choice without
     * maintaining 50 translations of our own.
     */
    fun dayLabels(): List<String> {
        val symbols = java.text.DateFormatSymbols(AppLocale.locale()).shortWeekdays
        return listOf(
            Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY,
            Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY,
        ).map { symbols[it] }
    }

    /** Current local (dayIndex, minuteOfDay) in the rule matcher's convention: Monday = 0. */
    fun nowDayMinute(): Pair<Int, Int> {
        val now = Calendar.getInstance()
        val dayIndex = when (now.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY    -> 0
            Calendar.TUESDAY   -> 1
            Calendar.WEDNESDAY -> 2
            Calendar.THURSDAY  -> 3
            Calendar.FRIDAY    -> 4
            Calendar.SATURDAY  -> 5
            Calendar.SUNDAY    -> 6
            else               -> 0
        }
        val currentMinute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return dayIndex to currentMinute
    }

    fun isActive(rules: List<ScheduleRule>): Boolean {
        if (rules.isEmpty()) return true
        val (dayIndex, currentMinute) = nowDayMinute()
        return isActive(rules, dayIndex, currentMinute)
    }

    fun isActive(rules: List<ScheduleRule>, dayIndex: Int, currentMinute: Int): Boolean {
        if (rules.isEmpty()) return true
        return rules.any { isActive(it.days, it.startMinute, it.endMinute, dayIndex, currentMinute) }
    }

    /**
     * Per-peer "should I share right now" check that respects a one-off temporary share
     * alongside the recurring schedule. The temp share, when active, overrides the
     * schedule so the user can push a quick "share for the next hour" without changing
     * their normal weekly hours. Order matters: the temporary share is the LAST gate
     * because it is a deliberate override - if it is set, sharing is allowed regardless
     * of the schedule, but sharingEnabled / precision / role checks upstream in the
     * caller still apply. null endsAt means no active temp share, so the schedule
     * decides.
     */
    fun isPeerSharingActive(
        rules: List<ScheduleRule>,
        dayIndex: Int,
        currentMinute: Int,
        tempEndsAtEpochSeconds: Long?,
        nowEpochSeconds: Long
    ): Boolean {
        if (tempEndsAtEpochSeconds != null && nowEpochSeconds < tempEndsAtEpochSeconds) return true
        return isActive(rules, dayIndex, currentMinute)
    }

    /**
     * Checks if the schedule is active for a specific rule and time. For an overnight
     * rule, the selected day is the day the window starts; its tail belongs to the next day.
     * The end minute is inclusive, so a rule ending at 23:59 covers the full last minute.
     */
    fun isActive(days: Int, startMinute: Int, endMinute: Int, dayIndex: Int, currentMinute: Int): Boolean {
        val todaySelected = days and (1 shl dayIndex) != 0
        if (startMinute <= endMinute) return todaySelected && currentMinute in startMinute..endMinute
        val previousDaySelected = days and (1 shl ((dayIndex + 6) % 7)) != 0
        return (todaySelected && currentMinute >= startMinute) ||
            (previousDaySelected && currentMinute <= endMinute)
    }

    /** [isActive] for the minute that contains [epochMs] in [zone]. */
    private fun isActiveAt(rules: List<ScheduleRule>, epochMs: Long, zone: ZoneId): Boolean {
        val local = Instant.ofEpochMilli(epochMs).atZone(zone)
        // Monday = 0, matching nowDayMinute().
        return isActive(rules, local.dayOfWeek.value - 1, local.hour * 60 + local.minute)
    }

    /** Whether a contact may know where we are at [epochMs]: both schedules allow it, or a temporary
     *  share, which must have started by then, still runs. */
    fun sharesAt(
        globalRules: List<ScheduleRule>,
        peerRules: List<ScheduleRule>,
        tempEndsAtEpochSeconds: Long?,
        epochMs: Long,
        zone: ZoneId,
    ): Boolean {
        if (tempEndsAtEpochSeconds != null && epochMs / 1000L < tempEndsAtEpochSeconds) return true
        return isActiveAt(globalRules, epochMs, zone) && isActiveAt(peerRules, epochMs, zone)
    }

    /**
     * Milliseconds from [nowMs] until [isActive] next returns true in [zone], or null when the
     * rules can never match (every rule's day-mask is empty). Returns 0 when the schedule is
     * active right now. This is elapsed time, so a clock change on the way doesn't move the start.
     */
    fun msUntilNextActive(rules: List<ScheduleRule>, nowMs: Long, zone: ZoneId): Long? {
        if (isActiveAt(rules, nowMs, zone)) return 0L
        return firstActiveMinuteAfter(nowMs, neverActive(rules)) { isActiveAt(rules, it, zone) }?.minus(nowMs)
    }

    /** A schedule without any day never allows sending: no need to look at every minute. */
    private fun neverActive(rules: List<ScheduleRule>) = rules.isNotEmpty() && rules.all { it.days and 0b1111111 == 0 }

    /** The first whole minute after [fromMs], within about a week, that [active] allows. */
    private inline fun firstActiveMinuteAfter(fromMs: Long, never: Boolean, active: (Long) -> Boolean): Long? {
        if (never) return null
        // Two hours past a week: when the clocks go back, the same local time next week is more
        // than seven days away.
        val searchEnd = fromMs + (7 * 1440 + 120) * MINUTE_MS
        var t = (fromMs / MINUTE_MS + 1) * MINUTE_MS
        while (t <= searchEnd) {
            if (active(t)) return t
            t += MINUTE_MS
        }
        return null
    }

    private const val MINUTE_MS = 60_000L

    /** [quietUntilMs] result for a stop with no resume within a week (e.g. a schedule with no days). */
    const val QUIET_INDEFINITELY = Long.MAX_VALUE

    /**
     * Whether sending to one contact stops within [horizonMs] of [nowMs], and if so when it
     * resumes, so the contact's app can hold back its "missed update" alert for a gap that is
     * planned rather than a device going dark. Returns 0 when sending continues throughout the
     * horizon, [QUIET_INDEFINITELY] when it doesn't resume within a week, and otherwise the
     * epoch ms of the first minute sending is allowed again.
     *
     * Sending at a minute needs the overall schedule ([globalRules]) and the contact's own
     * schedule ([peerRules]) to allow it, unless a temporary share ending at
     * [tempEndsAtEpochSeconds] is running, which overrides both. Pass empty [peerRules] for a
     * contact whose own schedule doesn't apply (the active supervisor).
     */
    fun quietUntilMs(
        globalRules: List<ScheduleRule>,
        peerRules: List<ScheduleRule>,
        tempEndsAtEpochSeconds: Long?,
        nowMs: Long,
        horizonMs: Long,
        zone: ZoneId,
    ): Long {
        if (globalRules.isEmpty() && peerRules.isEmpty()) return 0L
        fun sendingAt(epochMs: Long) = sharesAt(globalRules, peerRules, tempEndsAtEpochSeconds, epochMs, zone)
        // Minute boundaries from the next one, so "now" itself (already being sent) doesn't count.
        var t = (nowMs / MINUTE_MS + 1) * MINUTE_MS
        val horizonEnd = nowMs + horizonMs
        var stopAt = -1L
        while (t <= horizonEnd) {
            if (!sendingAt(t)) { stopAt = t; break }
            t += MINUTE_MS
        }
        // A temporary share can end between two ticks, even just before the
        // horizon ends. Resume still occurs on a local minute boundary.
        if (tempEndsAtEpochSeconds != null &&
            tempEndsAtEpochSeconds > nowMs / 1000L && tempEndsAtEpochSeconds <= horizonEnd / 1000L
        ) {
            val expiry = tempEndsAtEpochSeconds * 1000L
            if (!sendingAt(expiry)) stopAt = expiry
        }
        if (stopAt < 0) return 0L
        val never = neverActive(globalRules) || neverActive(peerRules)
        return firstActiveMinuteAfter(stopAt, never, ::sendingAt) ?: QUIET_INDEFINITELY
    }

    /**
     * Formats a minute-of-day schedule boundary via the app's central time formatter, so the
     * labels honour the user's 12/24-hour setting and match the locale-aware AM/PM strings used
     * everywhere else.
     */
    fun formatTime(minuteOfDay: Int): String = DisplayFormat.clockMinute(minuteOfDay)

    // English fallbacks only apply before DisplayFormat.init (e.g. JVM unit tests);
    // in the app the Application seeds the context first.
    fun formatDays(days: Int): String = when (days) {
        0b1111111 -> DisplayFormat.appString(com.locapeer.R.string.days_every_day) ?: "Every day"
        0b0011111 -> DisplayFormat.appString(com.locapeer.R.string.days_weekdays) ?: "Weekdays"
        0b1100000 -> DisplayFormat.appString(com.locapeer.R.string.days_weekends) ?: "Weekends"
        0          -> DisplayFormat.appString(com.locapeer.R.string.days_none) ?: "No days"
        else -> dayLabels().filterIndexed { i, _ -> (days shr i) and 1 == 1 }.joinToString(", ")
    }

    fun toSuburbPrecision(lat: Double, lng: Double): Pair<Double, Double> =
        Math.round(lat * 100) / 100.0 to Math.round(lng * 100) / 100.0
}

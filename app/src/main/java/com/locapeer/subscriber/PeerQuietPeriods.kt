package com.locapeer.subscriber

import android.content.Context
import androidx.core.content.edit
import com.locapeer.sharing.SharingSchedule

/**
 * Per-contact "updates stopped on purpose until" times, as told by the contact's own app (in a
 * heartbeat's quietUntilMs, or a kind-1072 pause notice). [MissedHeartbeatWorker] holds back its
 * alert while a contact is in such a planned gap. Kept in SharedPreferences next to the worker's
 * own alert state: it is a small, per-contact hint, not data worth a database migration.
 *
 * Each entry also stores the sender-clock time it was announced at, so a notice delivered late
 * (relay catch-up) cannot overwrite a newer one.
 */
object PeerQuietPeriods {
    private const val PREFS = "peer_quiet_periods"

    fun record(context: Context, deviceId: String, quietUntilMs: Long, announcedAtMs: Long) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = parse(sp.getString(deviceId, null))
        if (previous != null && previous.second > announcedAtMs) return
        // Skip writes that change nothing: most heartbeats announce no gap, and one inside an
        // announced gap repeats the same until/at pair. Without this every ping (5 s in live
        // mode) rewrote the prefs file. A newer announcement of the same gap still differs, so
        // it is written and an older notice can't replace it.
        if (previous == (quietUntilMs to announcedAtMs)) return
        if (quietUntilMs == 0L && previous == null) return
        sp.edit {
            if (quietUntilMs == 0L) remove(deviceId) else putString(deviceId, "$quietUntilMs,$announcedAtMs")
        }
    }

    /** The contact's announced quiet-until time (epoch ms), or 0 when none is known. Kept as
     *  announced for display and for the alert, which honours it only while the contact's
     *  "Respect planned pauses" is on. */
    fun quietUntil(context: Context, deviceId: String): Long =
        parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(deviceId, null))?.first ?: 0L

    fun clear(context: Context, deviceId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { remove(deviceId) }
    }

    private fun parse(value: String?): Pair<Long, Long>? {
        val parts = value?.split(',') ?: return null
        if (parts.size != 2) return null
        val until = parts[0].toLongOrNull() ?: return null
        val at = parts[1].toLongOrNull() ?: return null
        return until to at
    }
}

/**
 * True when a missed-update alert is held back by the contact's own announced pause. Three
 * things must hold: this is not a device we supervise (its alert is the signal that it went
 * dark, so nothing the device announces may hold it back), the contact's "Respect planned
 * pauses" is on, and the announced gap is current. An indefinite pause counts as current while
 * the switch is on; with it off the normal alert timing applies and the announcement is ignored.
 */
internal fun holdsAlertForAnnouncedPause(
    isSupervised: Boolean,
    respectPlannedPauses: Boolean,
    announcedQuietUntilMs: Long,
    nowMs: Long,
    graceMs: Long
): Boolean = !isSupervised && respectPlannedPauses &&
    isInPlannedGap(announcedQuietUntilMs, nowMs, graceMs)

/**
 * True while a missed-update alert should be held back: the contact announced a planned gap
 * ending at [quietUntilMs] (0 = none), and either it hasn't ended or less than [graceMs] has
 * passed since, which leaves the first heartbeat after the gap time to arrive.
 */
internal fun isInPlannedGap(quietUntilMs: Long, nowMs: Long, graceMs: Long): Boolean = when (quietUntilMs) {
    0L -> false
    SharingSchedule.QUIET_INDEFINITELY -> true
    // Rearranged so a large peer-supplied value can't overflow the sum.
    else -> nowMs - graceMs < quietUntilMs
}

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
 * (relay catch-up) cannot overwrite a newer one, and so the announced gap can be capped at
 * evaluation time ([alertQuietUntil]) without losing when it started.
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

    /** The contact's announced quiet-until time (epoch ms), or 0 when none is known. Used for
     *  display as announced; [alertQuietUntil] is the capped value the alert uses. */
    fun quietUntil(context: Context, deviceId: String): Long =
        parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(deviceId, null))?.first ?: 0L

    /**
     * The announced time, capped at [MAX_ANNOUNCED_GAP_MS] after the announcement it came with.
     * The stored value stays as announced, so the contact list can still show a deliberate pause;
     * only the missed-update alert is bounded. The cap is applied here rather than when the entry
     * is written, so an entry written by an older build - including the indefinite marker, which
     * a paused contact may never announce again - is bounded too.
     */
    fun alertQuietUntil(context: Context, deviceId: String): Long {
        val (until, announcedAtMs) =
            parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(deviceId, null))
                ?: return 0L
        return clampAnnouncedGap(until, announcedAtMs)
    }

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
 * Longest planned gap a contact may announce (7 days). Past this the missed-update alert is
 * due again even if the contact announced a pause with no planned end: the announcement is
 * peer-controlled, so it must not be able to silence our alert forever. The stored value is
 * left as announced, so the contact list still shows the pause they announced.
 */
internal const val MAX_ANNOUNCED_GAP_MS = 7L * 24 * 60 * 60 * 1000

/**
 * [quietUntilMs] with the gap capped at [MAX_ANNOUNCED_GAP_MS] after [announcedAtMs]. 0 (no
 * gap) and a time already in the past stay as sent. Written so a peer-supplied
 * [com.locapeer.sharing.SharingSchedule.QUIET_INDEFINITELY] cannot overflow the sum.
 */
internal fun clampAnnouncedGap(quietUntilMs: Long, announcedAtMs: Long): Long = when {
    quietUntilMs <= 0L -> 0L
    quietUntilMs <= announcedAtMs -> quietUntilMs
    else -> minOf(quietUntilMs, announcedAtMs + MAX_ANNOUNCED_GAP_MS)
}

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

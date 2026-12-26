package com.locapeer.subscriber

import android.content.Context
import androidx.core.content.edit

/**
 * The last SOS alert shown for each contact. An SOS that arrives late (either phone was off or
 * offline) still alerts, but the older ones that follow it, or a relay handing it over again, don't.
 */
internal object SosAlerts {
    private const val PREFS = "sos_alerts"

    /** The alert to show for an SOS sent at [sentAtMs], which is then taken as shown, or null for none. */
    fun next(context: Context, pubkey: String, sentAtMs: Long, nowMs: Long, isFresh: Boolean): SosAlert? {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val alert = nextSosAlert(lastShown(context, pubkey), sentAtMs, nowMs, isFresh) ?: return null
        sp.edit { putString(pubkey, "$sentAtMs,$nowMs") }
        return alert
    }

    fun lastShown(context: Context, pubkey: String): ShownSos? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(pubkey, null)
            ?.split(',')?.mapNotNull { it.toLongOrNull() }
            ?.takeIf { it.size == 2 }?.let { ShownSos(it[0], it[1]) }

    fun clear(context: Context, pubkey: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { remove(pubkey) }
    }

    /** Empties the store; part of "Delete Identity & Erase All Data". */
    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
    }
}

internal data class ShownSos(val sentAtMs: Long, val shownAtMs: Long)

/** [remember] is false for one that only updates the alert of the same SOS: they come every 15 seconds,
 *  and would soon push everything else out of the notification history. */
internal data class SosAlert(val remember: Boolean)

/** An SOS after a gap this long is a new one. */
private const val NEW_SOS_GAP_MS = 30 * 60_000L

internal fun nextSosAlert(shown: ShownSos?, sentAtMs: Long, nowMs: Long, isFresh: Boolean): SosAlert? {
    if (shown == null) return SosAlert(remember = true)
    // A fresh one always alerts: the clock that dated the last one may have been wrong.
    if (!isFresh && sentAtMs <= shown.sentAtMs) return null
    return SosAlert(
        remember = sentAtMs - shown.sentAtMs > NEW_SOS_GAP_MS || nowMs - shown.shownAtMs !in 0..NEW_SOS_GAP_MS
    )
}

package com.locapeer.subscriber

import android.content.Context
import androidx.core.content.edit

/**
 * The arrival announcements (kind 1077) already handled, per contact. A relay hands recent events
 * over again when the app restarts, and the relay client saves its own list of processed events
 * only now and then, so without this an old "arrived at Home" could alert twice or replace a newer
 * "left Home". Area names are kept only as hashes.
 *
 * Tracking alerts (kind 1058) are kept here too, for the same reason.
 */
internal object SeenArrivals {
    private const val PREFS = "seen_arrivals"

    /** Records the event and returns whether the user should be told about it. */
    fun accept(context: Context, pubkey: String, eventId: String, areaName: String, createdAt: Long): Boolean =
        accept(context, pubkey, SeenArrival(eventId, areaName.hashCode(), createdAt))

    /** The same for a tracking alert. They name no area, so only the event itself counts. */
    fun acceptTrackingAlert(context: Context, pubkey: String, eventId: String, createdAt: Long): Boolean =
        accept(context, trackingKey(pubkey), SeenArrival(eventId, eventId.hashCode(), createdAt))

    private fun trackingKey(pubkey: String) = "tracking:$pubkey"

    /** Roll back only this event if a later operation fails, leaving newer events intact. */
    fun forget(context: Context, pubkey: String, eventId: String, tracking: Boolean = false) {
        val key = if (tracking) trackingKey(pubkey) else pubkey
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val entries = parseSeenArrivals(sp.getString(key, null)).filterNot { it.eventId == eventId }
        sp.edit {
            if (entries.isEmpty()) remove(key) else putString(key, entries.joinToString(",") {
                "${it.eventId}:${it.area}:${it.createdAt}"
            })
        }
    }

    private fun accept(context: Context, key: String, entry: SeenArrival): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val entries = parseSeenArrivals(sp.getString(key, null))
        if (!isNewArrival(entries, entry)) return false
        sp.edit {
            putString(key, (entries + entry).takeLast(MAX_ENTRIES).joinToString(",") {
                "${it.eventId}:${it.area}:${it.createdAt}"
            })
        }
        return true
    }

    fun clear(context: Context, pubkey: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            remove(pubkey)
            remove(trackingKey(pubkey))
        }
    }

    fun clearAll(context: Context) {
        check(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().clear().commit()
        ) { "Could not clear seen-arrival state" }
    }

    private const val MAX_ENTRIES = 50
}

internal data class SeenArrival(val eventId: String, val area: Int, val createdAt: Long)

/** False for an event handled before, or one older than what is already known about its area. */
internal fun isNewArrival(seen: List<SeenArrival>, arrival: SeenArrival): Boolean =
    seen.none { it.eventId == arrival.eventId || (it.area == arrival.area && it.createdAt > arrival.createdAt) }

internal fun parseSeenArrivals(stored: String?): List<SeenArrival> =
    stored.orEmpty().split(',').mapNotNull { entry ->
        val parts = entry.split(':')
        if (parts.size != 3) return@mapNotNull null
        SeenArrival(parts[0], parts[1].toIntOrNull() ?: return@mapNotNull null, parts[2].toLongOrNull() ?: return@mapNotNull null)
    }

/**
 * The time to show for an arrival. The sender's own time is used when it fits the event it came
 * in; anything else (a wrong clock or a made-up value) falls back to when the event was written.
 */
internal fun arrivalTimeMs(atMs: Long, createdAtSec: Long): Long {
    val sentMs = createdAtSec * 1000L
    return if (atMs in (sentMs - MAX_ARRIVAL_CONFIRM_MS)..(sentMs + 60_000L)) atMs else sentMs
}

/** Generous bound on how long a crossing waits for its confirming fix (polls are at most 10 min). */
private const val MAX_ARRIVAL_CONFIRM_MS = 60 * 60_000L

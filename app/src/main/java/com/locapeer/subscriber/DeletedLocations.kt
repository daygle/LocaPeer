package com.locapeer.subscriber

import android.content.Context
import androidx.core.content.edit

/**
 * Up to when each contact's positions were deleted on this device. A relay can deliver a position
 * again after a restart, and one can arrive hours after it was recorded: without this it would bring
 * back what the contact or this user has deleted.
 */
object DeletedLocations {
    private const val PREFS = "deleted_locations"
    private const val EVERYONE = "*"

    /** Positions of [deviceId], or of every contact if null, from before [beforeMs] were deleted. */
    fun record(context: Context, deviceId: String?, beforeMs: Long) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = deviceId ?: EVERYONE
        if (beforeMs > sp.getLong(key, 0L)) sp.edit { putLong(key, beforeMs) }
    }

    /** Whether a position of [deviceId] from [timestampMs] was deleted, or would have been. */
    fun covers(context: Context, deviceId: String, timestampMs: Long): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return timestampMs < maxOf(sp.getLong(deviceId, 0L), sp.getLong(EVERYONE, 0L))
    }

    fun clear(context: Context, deviceId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { remove(deviceId) }
    }

    /** Empties the store; part of "Delete Identity & Erase All Data". */
    fun clearAll(context: Context) {
        check(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().clear().commit()
        ) { "Could not clear deleted-location state" }
    }
}

package com.locapeer.sos

import android.content.Context
import androidx.core.content.edit

/**
 * Device ids of the contacts who got this device's SOS alerts and don't know yet that it is over. Kept
 * across a restart of the app: one who is no longer an SOS contact by then still has to be told.
 */
internal object AlertedContacts {
    private const val PREFS = "sos_alerted_contacts"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context): Set<String> = prefs(context).all.keys.toSet()

    /** Written at once: the app can be killed right after the alert. */
    fun add(context: Context, deviceId: String) {
        if (!prefs(context).contains(deviceId)) prefs(context).edit(commit = true) { putBoolean(deviceId, true) }
    }

    fun remove(context: Context, deviceIds: Set<String>) = prefs(context).edit { deviceIds.forEach { remove(it) } }

    /** Empties the store; part of "Delete Identity & Erase All Data". */
    fun clearAll(context: Context) {
        check(prefs(context).edit().clear().commit()) { "Could not clear alerted contacts" }
    }
}

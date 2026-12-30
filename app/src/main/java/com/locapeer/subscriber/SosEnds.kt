package com.locapeer.subscriber

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.locapeer.data.entity.HeartbeatEntity
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

/**
 * When each contact last switched an SOS off (kind 1078). The stored SOS positions stay as they are, for
 * the history; [SosEnd.applyTo] is what stops the last of them from counting as an SOS that is on.
 */
internal object SosEnds {
    private const val PREFS = "sos_ends"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context, pubkey: String): SosEnd? = parse(prefs(context).getString(pubkey, null))

    /** Whether [end] is older than, or already covered by, a recorded end. */
    fun contains(context: Context, pubkey: String, end: SosEnd): Boolean =
        get(context, pubkey)?.covers(end.endedAtMs, end.receivedAtMs) == true

    /** Saves [end], and returns false if it was known already or an SOS ended after it. */
    fun record(context: Context, pubkey: String, end: SosEnd): Boolean {
        if (contains(context, pubkey, end)) return false
        prefs(context).edit { putString(pubkey, "${end.endedAtMs},${end.receivedAtMs},${end.intervalSeconds}") }
        return true
    }

    /** The end of each contact's last SOS by public key, now and whenever one changes. */
    fun observe(context: Context): Flow<Map<String, SosEnd>> = callbackFlow {
        val sp = prefs(context)
        fun read() = sp.all.mapNotNull { (key, value) -> parse(value as? String)?.let { key to it } }.toMap()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> val _ = trySend(read()) }
        sp.registerOnSharedPreferenceChangeListener(listener)
        val _ = trySend(read())
        awaitClose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    fun clear(context: Context, pubkey: String) = prefs(context).edit { remove(pubkey) }

    /** Empties the store; part of "Delete Identity & Erase All Data". */
    fun clearAll(context: Context) {
        check(prefs(context).edit().clear().commit()) { "Could not clear SOS end state" }
    }

    private fun parse(value: String?): SosEnd? = value?.split(',')?.mapNotNull { it.toLongOrNull() }
        ?.takeIf { it.size == 3 }?.let { SosEnd(it[0], it[1], it[2]) }
}

/** An SOS that ended at [endedAtMs] on the sender's clock, as heard at [receivedAtMs] on ours. Their
 *  regular updates come every [intervalSeconds]. */
internal data class SosEnd(val endedAtMs: Long, val receivedAtMs: Long, val intervalSeconds: Long) {
    /**
     * Whether an SOS alert sent at [sentAtMs] belongs to the SOS that ended. If the sender's clock ran
     * ahead and was then put right, a new SOS can look older than the end of the last one. In doubt it is
     * a new one.
     */
    fun covers(sentAtMs: Long, receivedAtMs: Long): Boolean =
        sentAtMs <= endedAtMs && (receivedAtMs <= this.receivedAtMs || sentAtMs <= this.receivedAtMs)

    /** [latest] as a regular update if its SOS is over, otherwise as it is. */
    fun applyTo(latest: HeartbeatEntity): HeartbeatEntity =
        if (latest.isSos && covers(latest.timestamp, latest.receivedAt)) {
            latest.copy(isSos = false, expectedIntervalSeconds = intervalSeconds)
        } else latest
}

/** Each contact's latest position, with an SOS that has ended shown as over. */
internal fun List<HeartbeatEntity>.withSosEnds(ends: Map<String, SosEnd>): List<HeartbeatEntity> =
    if (ends.isEmpty()) this else map { ends[it.deviceId]?.applyTo(it) ?: it }

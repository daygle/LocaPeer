package com.locapeer.peer

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Small event kinds that LocaPeer releases from before gift wrapping publish unwrapped and
 * addressed to a contact: heartbeats, SOS, track requests, delivery and read receipts, typing.
 * Current releases publish only gift wraps, so a signed event of one of these kinds from a
 * contact means the contact still runs an old release and can't exchange events with this
 * one. Direct messages (kind 44) are left out because they can be hundreds of kilobytes.
 */
internal val LEGACY_PROBE_KINDS = listOf(1040, 1041, 1042, 1047, 1048, 1053)

/** How far back the probe looks when the app starts. */
internal const val LEGACY_PROBE_LOOKBACK_S = 24 * 3600L

/** An old-release sighting older than this no longer marks the contact: they may have stopped
 *  using LocaPeer rather than still running the old release. */
internal const val OUTDATED_SIGHTING_MAX_AGE_S = 14 * 24 * 3600L

private const val MAX_TRACKED_SENDERS = 2000

/**
 * Which senders were last seen on an old release. A contact counts as outdated while their
 * newest old-format event is newer than their newest gift-wrapped one, so an old event that a
 * catch-up delivers after they updated does not mark them again.
 */
internal class AppVersionSightings {
    private val legacyAt = HashMap<String, Long>()
    private val modernAt = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) =
            size > MAX_TRACKED_SENDERS
    }

    /** Old-release sightings, for persisting. */
    val legacy: Map<String, Long> get() = legacyAt

    fun restoreLegacy(pubkey: String, createdAtSec: Long) {
        legacyAt[pubkey.lowercase()] = createdAtSec
    }

    /** Records an old-format event. True when the stored sightings changed. */
    fun sawLegacy(pubkey: String, createdAtSec: Long): Boolean {
        val key = pubkey.lowercase()
        if (createdAtSec <= (modernAt[key] ?: Long.MIN_VALUE)) return false
        if (createdAtSec <= (legacyAt[key] ?: Long.MIN_VALUE)) return false
        legacyAt[key] = createdAtSec
        return true
    }

    /** Records a gift-wrapped event. True when it cleared an old-release sighting. */
    fun sawModern(pubkey: String, createdAtSec: Long): Boolean {
        val key = pubkey.lowercase()
        if (createdAtSec > (modernAt[key] ?: Long.MIN_VALUE)) modernAt[key] = createdAtSec
        val legacy = legacyAt[key] ?: return false
        if (createdAtSec < legacy) return false
        legacyAt.remove(key)
        return true
    }

    /** Senders last seen on an old release within [OUTDATED_SIGHTING_MAX_AGE_S]. */
    fun outdated(nowSec: Long): Set<String> =
        legacyAt.filterValues { it >= nowSec - OUTDATED_SIGHTING_MAX_AGE_S }.keys.toSet()
}

/**
 * Contacts still running a LocaPeer release from before gift wrapping. Their events and ours no
 * longer reach each other, silently, so the contact list and their chat say they need to update.
 * Fed by [com.locapeer.subscriber.HeartbeatReceiver]; the old-release sightings survive restarts.
 */
@Singleton
class OutdatedContacts @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("outdated_contacts", Context.MODE_PRIVATE)
    private val lock = Any()
    private val sightings = AppVersionSightings()
    private val _outdated: MutableStateFlow<Set<String>>

    /** Lower-case public keys of contacts that need to update LocaPeer. */
    val outdated: StateFlow<Set<String>>

    init {
        val now = nowSec()
        val stale = mutableListOf<String>()
        for ((key, value) in prefs.all) {
            val at = value as? Long
            if (at == null || at < now - OUTDATED_SIGHTING_MAX_AGE_S) stale += key
            else sightings.restoreLegacy(key, at)
        }
        if (stale.isNotEmpty()) prefs.edit { stale.forEach { remove(it) } }
        _outdated = MutableStateFlow(sightings.outdated(now))
        outdated = _outdated.asStateFlow()
    }

    /** A known contact sent an old-format event dated [createdAtSec]. */
    fun sawLegacy(pubkey: String, createdAtSec: Long) = synchronized(lock) {
        if (createdAtSec < nowSec() - OUTDATED_SIGHTING_MAX_AGE_S) return@synchronized
        if (!sightings.sawLegacy(pubkey, createdAtSec)) return@synchronized
        prefs.edit { putLong(pubkey.lowercase(), createdAtSec) }
        publish()
    }

    /** [pubkey] sent a gift-wrapped event dated [createdAtSec]. */
    fun sawModern(pubkey: String, createdAtSec: Long) = synchronized(lock) {
        if (!sightings.sawModern(pubkey, createdAtSec)) return@synchronized
        prefs.edit { remove(pubkey.lowercase()) }
        publish()
    }

    private fun publish() {
        _outdated.value = sightings.outdated(nowSec())
    }

    private fun nowSec() = System.currentTimeMillis() / 1000L
}

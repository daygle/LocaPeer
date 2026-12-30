package com.locapeer.peer

import android.content.Context
import androidx.core.content.edit
import com.locapeer.nostr.ProtocolInfo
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

private const val PREFS = "outdated_contacts"
private const val MAX_TRACKED_SENDERS = 2000
private val DEFAULT_PROTOCOL = ProtocolInfo(speaks = 2, minReads = 2)
private const val REFRESH_INTERVAL_S = 3600L
private const val LEGACY_PREFIX = "l:"
private const val MODERN_PREFIX = "m:"
private const val PROTOCOL_PREFIX = "p:"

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

    fun restoreModern(pubkey: String, createdAtSec: Long) {
        modernAt[pubkey.lowercase()] = createdAtSec
    }

    /** The date of the newest gift-wrapped event seen from [pubkey]. */
    fun modernAt(pubkey: String): Long? = modernAt[pubkey.lowercase()]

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

    /** Drops everything known about [pubkey]. */
    fun forget(pubkey: String) {
        val key = pubkey.lowercase()
        legacyAt.remove(key)
        modernAt.remove(key)
    }

    /** Senders last seen on an old release within [OUTDATED_SIGHTING_MAX_AGE_S]. */
    fun outdated(nowSec: Long): Set<String> =
        legacyAt.filterValues { it >= nowSec - OUTDATED_SIGHTING_MAX_AGE_S }.keys.toSet()
}

/**
 * The newest protocol each sender declared (see com.locapeer.nostr.Protocol), with the date of
 * the event that said so. An older event delivered late never overrides a newer one.
 */
internal class ProtocolSightings {
    /** [at] is the date of the newest event declaring [info], [storedAt] the date last recorded. */
    private class Seen(var at: Long, val storedAt: Long, val info: ProtocolInfo)
    private val seen = HashMap<String, Seen>()

    // For senders with no record: the date of their newest event on the usual protocol. Those
    // events are not recorded (most senders never declare anything else), but an older, unusual
    // declaration delivered after one must not become the record.
    private val usualAt = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) =
            size > MAX_TRACKED_SENDERS
    }

    /** How [record] changed the stored record. */
    enum class Change { NONE, DATE, PROTOCOL }

    fun restore(pubkey: String, at: Long, info: ProtocolInfo) {
        seen[pubkey.lowercase()] = Seen(at, at, info)
    }

    /**
     * Notes an event dated [at] declaring [info]. True when it needs [record]: an unusual
     * declaration newer than the sender's usual-protocol events, or a changed or hour-newer one
     * from a sender with a record. Everything else only moves the usual-protocol date.
     */
    fun wants(pubkey: String, at: Long, info: ProtocolInfo): Boolean {
        val key = pubkey.lowercase()
        // The same declaration again only moves the date. Current releases declare theirs on every
        // event, so recording that each time would mean a lookup and a write per heartbeat.
        seen[key]?.let {
            if (it.info != info) return at > it.at
            if (at > it.at) it.at = at
            return at >= it.storedAt + REFRESH_INTERVAL_S
        }
        val usual = usualAt[key]
        if (info == DEFAULT_PROTOCOL) {
            if (usual == null || at > usual) usualAt[key] = at
            return false
        }
        return usual == null || at >= usual
    }

    /** Records [info] from an event dated [at]. */
    fun record(pubkey: String, at: Long, info: ProtocolInfo): Change {
        val key = pubkey.lowercase()
        val current = seen[key]
        if (current != null) {
            // [wants] may already have moved the date to this same event's.
            val refreshes = current.info == info && at == current.at && at > current.storedAt
            if (at <= current.at && !refreshes) return Change.NONE
        }
        if (current == null && at < (usualAt[key] ?: Long.MIN_VALUE)) return Change.NONE
        seen[key] = Seen(at, at, info)
        usualAt.remove(key)
        // The date is stored too, so a delayed older event can't override this after a restart.
        return if (current?.info == info) Change.DATE else Change.PROTOCOL
    }

    /** Drops everything known about [pubkey]. */
    fun forget(pubkey: String) {
        val key = pubkey.lowercase()
        seen.remove(key)
        usualAt.remove(key)
    }

    fun has(pubkey: String) = pubkey.lowercase() in seen

    fun of(pubkey: String): ProtocolInfo? = seen[pubkey.lowercase()]?.info

    /** Senders this release can't read. */
    fun unreadable(): Set<String> = seen.filterValues { !it.info.readableByUs }.keys.toSet()

    /** Senders that can't read this release. */
    fun cantReadUs(): Set<String> = seen.filterValues { !it.info.readsUs }.keys.toSet()
}

/**
 * Contacts still running a LocaPeer release from before gift wrapping. Their events and ours no
 * longer reach each other, silently, so the contact list and their chat say they need to update.
 * Fed by [com.locapeer.subscriber.HeartbeatReceiver].
 *
 * Both kinds of sighting that decide a mark survive restarts: the old-release ones, and the
 * current-release one that cleared a mark or kept an old event from making one. Without the
 * second, an old receipt the next start's catch-up delivers would mark an updated contact again,
 * and their gift-wrapped events, already seen, would not come back to clear it.
 */
@Singleton
class OutdatedContacts @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()
    private val sightings = AppVersionSightings()
    private val protocols = ProtocolSightings()
    private val _outdated: MutableStateFlow<Set<String>>
    private val _mustUpdateFor: MutableStateFlow<Set<String>>

    /** Lower-case public keys of contacts that need to update LocaPeer. */
    val outdated: StateFlow<Set<String>>

    /** Lower-case public keys of contacts that run a protocol this release can't speak to: the
     *  user has to update LocaPeer to reach them. */
    val mustUpdateFor: StateFlow<Set<String>>

    // When the published set was last recomputed. Marks expire with time, not only with events.
    private var publishedAtSec = 0L

    init {
        val now = nowSec()
        val stale = mutableListOf<String>()
        for ((key, value) in prefs.all) {
            val pubkey = key.drop(2)
            if (key.startsWith(PROTOCOL_PREFIX)) {
                val fields = (value as? String)?.split(',')?.mapNotNull { it.toLongOrNull() }
                if (fields?.size == 3) {
                    protocols.restore(pubkey, fields[0], ProtocolInfo(fields[1].toInt(), fields[2].toInt()))
                } else {
                    stale += key
                }
                continue
            }
            val at = value as? Long
            when {
                at == null || at < now - OUTDATED_SIGHTING_MAX_AGE_S -> stale += key
                key.startsWith(LEGACY_PREFIX) -> sightings.restoreLegacy(pubkey, at)
                key.startsWith(MODERN_PREFIX) -> sightings.restoreModern(pubkey, at)
                else -> stale += key
            }
        }
        if (stale.isNotEmpty()) prefs.edit { stale.forEach { remove(it) } }
        _outdated = MutableStateFlow(sightings.outdated(now) + protocols.unreadable())
        _mustUpdateFor = MutableStateFlow(protocols.cantReadUs())
        publishedAtSec = now
        outdated = _outdated.asStateFlow()
        mustUpdateFor = _mustUpdateFor.asStateFlow()
    }

    /** The protocol [pubkey] last declared, or null if they never declared anything newer than
     *  protocol 2. Lets this release keep sending an older format to a contact that hasn't
     *  updated yet. */
    fun protocolOf(pubkey: String): ProtocolInfo? = synchronized(lock) { protocols.of(pubkey) }

    /**
     * Whether [protocolSeen] from [pubkey] is worth recording, which needs a database lookup to
     * check they are a contact. Most events carry the usual protocol from someone with no record,
     * and need neither.
     */
    fun wantsProtocol(pubkey: String, createdAtSec: Long, protocolSeen: ProtocolInfo): Boolean =
        synchronized(lock) { protocols.wants(pubkey, createdAtSec, protocolSeen) }

    /** A known contact sent an event dated [createdAtSec] declaring [info]. */
    fun sawProtocol(pubkey: String, createdAtSec: Long, info: ProtocolInfo) = synchronized(lock) {
        val change = protocols.record(pubkey, createdAtSec, info)
        if (change == ProtocolSightings.Change.NONE) return@synchronized
        prefs.edit {
            putString(PROTOCOL_PREFIX + pubkey.lowercase(), "$createdAtSec,${info.speaks},${info.minReads}")
        }
        if (change == ProtocolSightings.Change.PROTOCOL) publish(nowSec())
    }

    /** A known contact sent an old-format event dated [createdAtSec]. */
    fun sawLegacy(pubkey: String, createdAtSec: Long) = synchronized(lock) {
        val now = nowSec()
        val recent = createdAtSec >= now - OUTDATED_SIGHTING_MAX_AGE_S
        if (recent && sightings.sawLegacy(pubkey, createdAtSec)) {
            prefs.edit { putLong(LEGACY_PREFIX + pubkey.lowercase(), createdAtSec) }
            publish(now)
        } else {
            if (recent) storeOverrulingModern(pubkey, createdAtSec)
            refreshIfDue(now)
        }
    }

    // The probe delivers the same old event again after a restart, when the newer gift-wrapped one
    // that overruled it is no longer in memory.
    private fun storeOverrulingModern(pubkey: String, legacyAtSec: Long) {
        val modernAt = sightings.modernAt(pubkey) ?: return
        val key = MODERN_PREFIX + pubkey.lowercase()
        if (modernAt < legacyAtSec || prefs.getLong(key, Long.MIN_VALUE) >= legacyAtSec) return
        prefs.edit { putLong(key, modernAt) }
    }

    /** [pubkey] sent a gift-wrapped event dated [createdAtSec]. */
    fun sawModern(pubkey: String, createdAtSec: Long) = synchronized(lock) {
        val now = nowSec()
        if (sightings.sawModern(pubkey, createdAtSec)) {
            val key = pubkey.lowercase()
            prefs.edit {
                remove(LEGACY_PREFIX + key)
                putLong(MODERN_PREFIX + key, createdAtSec)
            }
            publish(now)
        } else {
            refreshIfDue(now)
        }
    }

    /** Contact removal calls this: nothing else prunes a removed contact's stored records. */
    fun forget(pubkey: String) = synchronized(lock) {
        sightings.forget(pubkey)
        protocols.forget(pubkey)
        val key = pubkey.lowercase()
        prefs.edit {
            remove(LEGACY_PREFIX + key)
            remove(MODERN_PREFIX + key)
            remove(PROTOCOL_PREFIX + key)
        }
        publish(nowSec())
    }

    /** Recompute expired marks without waiting for another event from the contact. */
    fun refreshExpired() = synchronized(lock) { refreshIfDue(nowSec()) }

    // Incoming events and the periodic application refresh call this, so an aged-out mark is
    // dropped from the published set even if that contact never sends anything again.
    private fun refreshIfDue(now: Long) {
        if (now - publishedAtSec >= REFRESH_INTERVAL_S) publish(now)
    }

    private fun publish(now: Long) {
        publishedAtSec = now
        _outdated.value = sightings.outdated(now) + protocols.unreadable()
        _mustUpdateFor.value = protocols.cantReadUs()
    }

    private fun nowSec() = System.currentTimeMillis() / 1000L

    companion object {
        /** Empties the store; part of "Delete Identity & Erase All Data". */
        fun clearAll(context: Context) {
            check(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().clear().commit()
            ) { "Could not clear outdated-contact state" }
        }
    }
}

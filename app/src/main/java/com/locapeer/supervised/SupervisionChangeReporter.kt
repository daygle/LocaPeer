package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.util.backgroundScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Visibility layer for supervised mode (kind 1069): whenever the supervised device
 * changes something that affects HOW its location is shared while under an approved
 * unlock - pausing a peer, precision, roles, SOS contacts, temporary shares, schedules -
 * the change is reported to the supervisor as a compact machine-readable entry. Entries
 * batch up over a short debounce so a burst of edits becomes ONE summary event and ONE
 * notification, and the supervisor sees "what changed" even though the change itself was
 * permitted. Areas are string constants so the supervisor side renders them locally.
 *
 * Entries are persisted the moment they are recorded and cleared only after a summary was
 * published, so a process death inside the debounce window - or a publish that throws -
 * no longer drops a change the supervisor was owed; the next flush or start sends it.
 *
 * Each entry also remembers WHICH supervisor it was reported to, and a flush drops (rather
 * than re-addresses) anything queued for a supervision that has since ended or moved to
 * another supervisor: a summary is visibility for the supervisor of the moment, not a
 * broadcast to whoever happens to be configured when a relay comes back.
 */
@Singleton
class SupervisionChangeReporter @Inject constructor(
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences
) {
    object Areas {
        /** Paused sharing toward a peer. */          const val PAUSE = "PAUSE"
        /** Resumed sharing toward a peer. */          const val RESUME = "RESUME"
        /** Changed a peer's precision mode. */        const val PRECISION = "PRECISION"
        /** Changed the send role toward a peer. */    const val ROLE = "ROLE"
        /** Started a temporary share with a peer. */  const val TEMP_SHARE_START = "TEMP_SHARE_START"
        /** Ended a temporary share. */                const val TEMP_SHARE_END = "TEMP_SHARE_END"
        /** Changed a peer's SOS-contact status. */    const val SOS_CONTACT = "SOS_CONTACT"
        /** Changed the global sharing schedule. */    const val GLOBAL_SCHEDULE = "GLOBAL_SCHEDULE"
        /** Changed a peer's sharing schedule. */       const val SCHEDULE_PEER = "SCHEDULE_PEER"
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = backgroundScope("SupervisionChangeReporter")
    private val mutex = Mutex()
    /** Serialises flush passes: a restored summary and a report can both trigger one. */
    private val flushMutex = Mutex()
    /** The unsent entries; mirrored to DataStore on every mutation. */
    private val buffer = mutableListOf<SettingsChangeEntry>()
    private var flushJob: Job? = null

    // One summary event can carry at most this many entries; the rest are dropped by the
    // receiver-side bound too, and peer names are bound here so the notification can render
    // the list without surprise.
    private val maxPeerNameChars = 32
    private val flushDebounceMs = 10_000L

    // All buffer operations await restoration; otherwise a report can win the mutex before
    // the persisted entries have been read and overwrite them with a one-entry buffer.
    private val initialization = scope.async {
        mutex.withLock { loadPersistedLocked() }
    }

    init {
        // Finish a summary a process death interrupted: its entries were persisted when they
        // were recorded, so only the publish is missing. Run immediately instead of waiting
        // for the debounce or for another settings change.
        scope.launch {
            initialization.await()
            flush()
        }
        // Retry whenever a relay becomes reachable, not only at start: entries recorded during
        // an outage (or a summary whose publish threw) must go out as soon as the connection
        // returns, instead of waiting for another settings change to start a new debounce.
        scope.launch {
            relayClient.relayStatus
                .map { status -> status.values.any { connected -> connected } }
                .distinctUntilChanged()
                .filter { connected -> connected }
                .collect { flush() }
        }
    }

    /** Record one change. Fire-and-forget: report() must never make the surrounding
     *  settings change fail-or-slow, so everything non-trivial runs in our scope. */
    fun report(area: String, peerName: String? = null) {
        scope.launch {
            val settings = prefs.settings.first()
            // Only relevant while supervision is active; early-out keeps unsupervised
            // devices' reports a no-op (callers also check, belt-and-braces).
            if (!settings.supervisionActive || settings.supervisorPubkey.isBlank()) return@launch
            val entry = SettingsChangeEntry(
                area = area,
                peerName = peerName?.take(maxPeerNameChars),
                supervisorPubkey = settings.supervisorPubkey
            )
            var shouldScheduleFlush: Boolean
            initialization.await()
            mutex.withLock {
                // Bound the buffer by what it may hold, not by what one summary may carry: a
                // burst larger than MAX_ENTRIES_PER_SUMMARY goes out as several summaries, so
                // capping the buffer at that size silently dropped every change after the eighth.
                if (buffer.size < MAX_PERSISTED_ENTRIES) buffer.add(entry)
                // Persist before the debounce even starts: a kill in the next 10 s would
                // otherwise lose a change the supervisor is entitled to know about.
                persistLocked()
                shouldScheduleFlush = buffer.isNotEmpty()
            }
            if (shouldScheduleFlush) scheduleFlush()
        }
    }

    private fun scheduleFlush() {
        flushJob?.cancel()
        flushJob = scope.launch {
            delay(flushDebounceMs)
            flush()
        }
    }

    private suspend fun flush() {
        initialization.await()
        // A burst can hold more than one summary (up to MAX_PERSISTED_ENTRIES entries, eight per
        // event). Publish them in order now; a batch smaller than a full one means nothing is
        // left, and any remainder waits for the next debounce or reconnect. The mutex is taken
        // per summary, never around the loop, so this pass cannot block on itself.
        repeat(MAX_SUMMARIES_PER_FLUSH) { if (!flushOneSummary()) return }
    }

    /** One summary; true when it carried a full batch, so more entries may be waiting. Caller
     *  has awaited [initialization] and does not hold [flushMutex]. */
    private suspend fun flushOneSummary(): Boolean {
        flushMutex.withLock {
            val settings = prefs.settings.first()
            val supervisorPubkey = settings.supervisorPubkey
            // Entries recorded under a supervision that has ended are dropped, not sent to
            // whoever is configured now: they describe changes to a party who was not the
            // supervisor when they happened.
            if (!settings.supervisionActive || supervisorPubkey.isBlank()) {
                mutex.withLock {
                    if (buffer.isEmpty()) return false
                    buffer.clear()
                    persistLocked()
                }
                return false
            }
            // Blank covers entries persisted by a build that did not record the addressee:
            // they were queued while supervised, so the current supervisor still owns them.
            val (entries, stale) = mutex.withLock {
                if (buffer.isEmpty()) return false
                val current = buffer.filter {
                    it.supervisorPubkey.isEmpty() || it.supervisorPubkey == supervisorPubkey
                }
                // The receiver renders eight entries per summary and truncates the rest, so a
                // longer buffer leaves the remainder queued here for the next summary instead.
                current.take(MAX_ENTRIES_PER_SUMMARY) to (buffer - current.toSet())
            }
            if (stale.isNotEmpty()) {
                // Addressed to a supervisor this device no longer reports to; it can never
                // become deliverable, so dropping it keeps the buffer from filling up.
                mutex.withLock {
                    buffer.removeAll(stale.toSet())
                    persistLocked()
                }
            }
            if (entries.isEmpty()) return false
            try {
                val (privHex, pubHex) = keyManager.ensureKeypair()
                // The addressee is local bookkeeping; blank it so it is left out of the wire
                // payload (defaults are not encoded) instead of repeating the recipient's own
                // key in every entry.
                val payload = json.encodeToString(
                    SettingsChangeSummaryPayload(entries = entries.map { it.copy(supervisorPubkey = "") })
                )
                val encrypted = crypto.nip44Encrypt(crypto.hexToBytes(privHex), supervisorPubkey, payload)
                relayClient.publishEvent(
                    NostrEvent.build(
                        privKeyHex = privHex,
                        pubKeyHex = pubHex,
                        kind = NostrEventKind.SETTINGS_CHANGE_SUMMARY,
                        content = encrypted,
                        tags = listOf(listOf("p", supervisorPubkey)),
                        crypto = crypto
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the entries: they stay persisted and go out on the next flush or start.
                android.util.Log.w(TAG, "Failed to send settings change summary", e)
                return false
            }
            mutex.withLock {
                // Drop exactly the occurrences this summary carried, and nothing else: a
                // change reported while it was being published stays queued for the next one,
                // and so does a repeated PAUSE/RESUME that equals a sent entry but sits past
                // the batch boundary (removeAll would have dropped both, unsent).
                val unsent = entries.toMutableList()
                val iterator = buffer.iterator()
                while (iterator.hasNext()) {
                    if (unsent.remove(iterator.next())) iterator.remove()
                }
                persistLocked()
            }
            // A full summary means more may be buffered: the caller sends the next one.
            return entries.size == MAX_ENTRIES_PER_SUMMARY
        }
    }

    /** Restore entries a previous process had not sent yet; unreadable state is discarded
     *  rather than retried forever, and the kept set is written back so the blob is bounded. */
    private suspend fun loadPersistedLocked(): List<SettingsChangeEntry> {
        val raw = prefs.getSupervisionChangeBufferJson() ?: return emptyList()
        val restored = runCatching {
            json.decodeFromString<List<SettingsChangeEntry>>(raw)
        }.getOrDefault(emptyList())
        buffer.clear()
        buffer.addAll(restored.take(MAX_PERSISTED_ENTRIES))
        if (buffer.isEmpty() || buffer.size != restored.size) persistLocked()
        return buffer.toList()
    }

    private suspend fun persistLocked() {
        prefs.setSupervisionChangeBufferJson(
            if (buffer.isEmpty()) null else json.encodeToString(buffer.toList())
        )
    }

    private companion object {
        const val TAG = "SupervisionChangeReporter"

        /** Entries a single summary event may carry (the receiver bounds its own list too). */
        const val MAX_ENTRIES_PER_SUMMARY = 8

        /** Backstop for a blob that survived many crashes; a summary never needs this many. */
        const val MAX_PERSISTED_ENTRIES = 64

        /** Summaries one flush may publish; eight per summary drains a full buffer in one pass. */
        const val MAX_SUMMARIES_PER_FLUSH = 8
    }
}

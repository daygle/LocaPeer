package com.locapeer.nostr

import android.content.Context
import com.locapeer.util.backgroundScope
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.PendingMessageEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.HARDCODED_RELAYS
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLPeerUnverifiedException

private const val TAG = "NostrRelayClient"
/**
 * How often every connected relay is probed for liveness (see [keepAliveAction]). One shared
 * timer probes all sockets at once, so N relays cost one radio wake-up per interval instead
 * of the N unsynchronised wake-ups that per-socket WebSocket pings cost on cellular (each
 * paying the full radio ramp-up and tail). Two minutes stays far inside mobile-carrier NAT
 * idle timeouts.
 */
private const val KEEPALIVE_INTERVAL_MS = 120_000L
/**
 * The same while the phone sleeps with the screen off, when only the location service wakes it (see
 * [NostrRelayClient.onDeviceAwake]). Longer, because each probe then costs a radio wake-up of its own.
 */
private const val KEEPALIVE_ASLEEP_INTERVAL_MS = 5 * 60_000L
/** How long the phone must have been awake since the last probe before the next tick may judge it:
 *  an answer can still be waiting to be read when the phone has only just woken up. */
private const val KEEPALIVE_MIN_AWAKE_MS = 5_000L
/** Subscription id of the keep-alive probe. Reused, so a REQ replaces the previous probe. */
private const val KEEPALIVE_SUBSCRIPTION_ID = "lp-keepalive"

/**
 * The keep-alive probe: a NIP-01 REQ for an event id that cannot exist. Every relay must
 * answer a REQ with EOSE (or CLOSED, e.g. auth-required), so any answer proves the socket
 * is alive, and the query costs the relay a single index miss.
 */
private val KEEPALIVE_PROBE_FRAME =
    "[\"REQ\",\"$KEEPALIVE_SUBSCRIPTION_ID\",{\"ids\":[\"${"0".repeat(64)}\"],\"limit\":1}]"

/**
 * How much a relay must have sent to count as being in the middle of a large message. While it is,
 * its answer to a probe waits behind that message, and on a very slow link one photo takes longer
 * than an interval; dropping the socket then would only start it over. Far above what WebSocket
 * pings add up to, so a relay that sends nothing else is still recycled.
 */
internal const val LARGE_MESSAGE_BYTES = 4 * 1024L

private const val KEEPALIVE_CLOSE_FRAME = "[\"CLOSE\",\"$KEEPALIVE_SUBSCRIPTION_ID\"]"
// A connection must stay open this long before a close resets the reconnect backoff.
private const val STABLE_CONNECTION_NANOS = 60_000_000_000L
// A relay silent this long during catch-up no longer holds back the catch-up checkpoint, unless a
// large message from it is still arriving.
private const val SILENT_RELAY_TIMEOUT_MS = 60_000L
// How long after the first relay finished a catch-up one that dropped partway through its own may
// take to reconnect. Several attempts, even at the longest backoff.
private const val DROPPED_RELAY_TIMEOUT_MS = 15 * 60_000L
// Offline-queue bounds for HEARTBEAT events (see PendingMessageDao). They fill the gap in the
// contacts' trail once this device is back online, but unlike queued messages they must not
// accumulate without limit: keep a day of them, and the newest of all contacts' per relay.
// SOS (a different kind) has its own bounds.
private const val HEARTBEAT_QUEUE_PATTERN = "%\"kind\":${NostrEventKind.HEARTBEAT}%"
private const val HEARTBEAT_QUEUE_MAX_AGE_MS = 24 * 60 * 60_000L // 24h
private const val HEARTBEAT_QUEUE_MAX_PER_RELAY = 300
// SOS alerts repeat every 15 s while active, so a long dead zone would otherwise queue thousands
// per relay. Kept for a day too, so contacts still learn of an SOS that began and ended offline.
private const val SOS_QUEUE_PATTERN = "%\"kind\":${NostrEventKind.SOS_ALERT}%"
private const val SOS_QUEUE_MAX_AGE_MS = 24 * 60 * 60_000L // 24h
private const val SOS_QUEUE_MAX_PER_RELAY = 600
// How long a sent event waits for the relay's OK before it may be assumed delivered (relays that
// never send one must not keep events queued forever). See OutboxAckTracker.
private const val OUTBOX_ACK_TIMEOUT_MS = 30_000L
internal const val LEGACY_CATCH_UP_LIMIT = 1000
/** Gift wrap ids remembered as opened; above a catch-up page, so one replay is all skipped. */
private const val OPENED_WRAPS_CAP = 4000
private const val WRAP_BUCKET = "gift-wrap"
private const val HISTORY_SUBSCRIPTION_PREFIX = "lp-history-"
/** How a relay's `["OK", ...]` answer starts on the wire (relays send compact JSON). */
private const val OK_FRAME_PREFIX = "[\"OK\""
/** How a relay's `["EVENT", ...]` frame starts on the wire. */
private const val EVENT_FRAME_PREFIX = "[\"EVENT\""
/** How a relay's NIP-42 `["AUTH", challenge]` starts on the wire. */
private const val AUTH_FRAME_PREFIX = "[\"AUTH\""
/** Longest NIP-42 challenge this client signs; real relays send 32-64 characters. */
private const val MAX_AUTH_CHALLENGE_CHARS = 256
/** Least time between two answers to one relay; an honest relay sends one challenge per socket. */
private const val AUTH_MIN_INTERVAL_MS = 1_000L
// Outbox flush pacing. A flush keeps at most this many events awaiting the relay's OK, so a long
// offline queue is not written to the socket in one burst: relays throttle per connection (the
// LocaPeer relay answers "rate-limited:" past its burst and closes - and eventually bans - a
// client that keeps sending into the limit).
internal const val OUTBOX_FLUSH_WINDOW = 16
private const val OUTBOX_WINDOW_POLL_MS = 50L
// After a transient rejection (rate-limited:, error:, auth-required:) the relay's outbox flush
// pauses and is retried on its own, instead of waiting for the next reconnect.
private const val OUTBOX_RETRY_BASE_MS = 5_000L
private const val OUTBOX_RETRY_MAX_MS = 300_000L
// A failed incoming event is released back to the relays after a short delay, so a batch of
// failures results in one replay instead of one reconnect storm per event. Repeats back off so
// a permanently failing event cannot hammer the relay.
private const val INBOUND_RETRY_REPLAY_DELAY_MS = 1_000L
private const val INBOUND_RETRY_REPLAY_MAX_DELAY_MS = 5 * 60_000L
// How long the single sender waits before checking again whether a first relay is available.
private const val OUTGOING_RETRY_WAIT_MS = 5_000L
// Completed hand-offs are remembered briefly so a caller can await the result after publishing.
private const val COMPLETED_HANDOFFS_MAX = 512
// Keep bursts of verified relay events bounded while the ordered downstream collector is busy.
// The count must comfortably exceed a catch-up replay (the heartbeat catch-up asks for up to
// 1,000 events), so ordinary restore never trips the overflow path; the byte budget is the real
// memory bound when a relay sends fewer but much larger events.
private const val INBOUND_EVENT_QUEUE_CAPACITY = 2_048
private const val INBOUND_EVENT_QUEUE_MAX_BYTES = 32 * 1024 * 1024L
// Resume reading only once the drainer has worked through most of the backlog, so a replay
// cannot immediately re-overflow and turn into a reconnect loop.
private const val INBOUND_EVENT_QUEUE_RESUME_BYTES = 8 * 1024 * 1024L
// The same hysteresis for the event count, so an overflow caused by many small events (well under
// the byte budget) also waits for the backlog to shrink before replaying.
private const val INBOUND_EVENT_QUEUE_RESUME_COUNT = INBOUND_EVENT_QUEUE_CAPACITY / 4

// Approximate retained UTF-16 strings and collection overhead, including peer-controlled tags.
// Keep the same estimate on enqueue and dequeue so the byte reservation is balanced.
internal fun incomingEventBytes(event: NostrEvent): Long {
    val stringChars = event.id.length.toLong() + event.pubkey.length + event.sig.length + event.content.length
    return 256L + 2L * stringChars + event.tags.sumOf { tag ->
        32L + tag.sumOf { value -> 24L + 2L * value.length }
    }
}

/**
 * When the next keep-alive tick is due: [intervalMs] after the last one, and not before the phone
 * has been awake for [KEEPALIVE_MIN_AWAKE_MS] since. Uptime stops while the CPU sleeps, elapsed time
 * doesn't. 0 when it is due now.
 */
internal fun keepAliveDelayMs(intervalMs: Long, sinceTickElapsedMs: Long, sinceTickUptimeMs: Long): Long =
    maxOf(intervalMs - sinceTickElapsedMs, KEEPALIVE_MIN_AWAKE_MS - sinceTickUptimeMs, 0L)

/** What a keep-alive tick does for one relay. */
internal enum class KeepAliveAction { NONE, PROBE, WAIT, RECYCLE }

/**
 * The keep-alive decision for one relay at a tick: nothing while it has no open socket, a
 * fresh probe when the relay has answered since the last one, and a recycle when the last
 * probe - sent at least a whole interval ago - is still unanswered. That matches the detection
 * latency of a WebSocket ping, which fails the socket when a pong is missing by the next ping.
 * A relay still in the middle of a large message ([receivedSinceLastTick] bytes) is waited for,
 * and so is one that may not have the probe yet because this phone is [stillSending] what went
 * out before it.
 */
internal fun keepAliveAction(
    connected: Boolean,
    probeUnanswered: Boolean,
    receivedSinceLastTick: Long,
    stillSending: Boolean,
): KeepAliveAction = when {
    !connected -> KeepAliveAction.NONE
    probeUnanswered && (stillSending || receivedSinceLastTick >= LARGE_MESSAGE_BYTES) -> KeepAliveAction.WAIT
    probeUnanswered -> KeepAliveAction.RECYCLE
    else -> KeepAliveAction.PROBE
}

/** True once [event]'s own NIP-40 `expiration` has passed, so sending it is pointless. */
internal fun isExpired(event: NostrEvent, nowSec: Long): Boolean =
    event.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
        ?.let { it <= nowSec } ?: false

/** Subscription id of the probe for contacts still on a release from before gift wrapping. */
internal const val LEGACY_PROBE_SUBSCRIPTION_ID = "lp-legacy"

/** A contact's old-format event, seen on [LEGACY_PROBE_SUBSCRIPTION_ID]: its author and date. */
internal data class LegacySighting(val pubkey: String, val createdAt: Long)

// Room for a whole probe catch-up from several relays (200 events each) while the collector
// looks each author up in the database.
private const val LEGACY_SIGHTINGS_BUFFER = 1024

internal sealed interface RelayUpdate {
    /** [wrappedAt] is the date on the gift wrap, in epoch seconds; see [GiftWrap.wrap].
     *  [wrapId] is its event id, so a handler can release the wrap for replay after a failure. */
    data class Event(val event: NostrEvent, val wrappedAt: Long, val wrapId: String = "") : RelayUpdate
    data class CatchUpComplete(val subscriptionId: String) : RelayUpdate
}

@Singleton
class NostrRelayClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pendingMessageDao: PendingMessageDao,
    private val peerDao: PeerDao,
    private val prefs: AppPreferences,
    private val crypto: CryptoUtils,
    private val keyManager: KeyManager,
) {
    private val json by lazy { 
        Json { 
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
    private val scope by lazy { backgroundScope(TAG) }

    /**
     * Serialises every write to the outbox with [purgeQueuedFor]. The queue is filled from
     * coroutines that run after a send fails or a socket closes, so without one lock a purge of a
     * removed contact and a retry landing at the same moment could put the row back afterwards.
     * A flush also holds this lock from the row check through the socket send.
     */
    private val outboxMutex = Mutex()

    /**
     * Contacts removed while this process has been running. An insert that was already on its way
     * when the purge ran - a failed send, a socket close, a rate-limited rejection - still holds
     * the old event and would put the row back afterwards, so [queuePending] asks this set first.
     * Guarded by [outboxMutex]. The three control kinds are exempt: they are how the contact
     * learns the relationship ended.
     */
    private val removedRecipients = RemovedRecipients(
        exemptKinds = setOf(
            NostrEventKind.PEER_REMOVED,
            NostrEventKind.DELETE_MY_MESSAGES,
            NostrEventKind.DELETE_MY_LOCATION
        )
    )

    @Volatile private var isStarted = false
    @Volatile var isOnline = false
        private set

    private val client by lazy {
        OkHttpClient.Builder()
            // No per-socket WebSocket ping: each socket would ping on its own schedule, so
            // N relays would cost N unsynchronised radio wake-ups per interval. One shared
            // keep-alive timer probes every socket together instead (see [startKeepAlive]).
            // A socket killed by a network handover is recycled straight away by
            // [networkCallback], so the probe is only the backstop for a silently-dead
            // connection, not the main way one is noticed.
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // TLS only: isValidRelayUrl already restricts targets to wss://, and leaving
            // CLEARTEXT out means no code path can ever open an unencrypted relay socket.
            // The second spec allows older cipher suites for self-hosted relays, on TLS 1.2 or
            // newer only; COMPATIBLE_TLS itself would also accept TLS 1.0 and 1.1.
            .connectionSpecs(listOf(
                ConnectionSpec.MODERN_TLS,
                ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
                    .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                    .build(),
            ))
            .addInterceptor(ReceivedBytes.interceptor)
            .build()
    }

    /** Opens the relay sockets; replaced in tests. */
    internal var sockets: () -> WebSocket.Factory = { client }

    private val relays by lazy { ConcurrentHashMap<String, RelayConnection>() }

    /** Guards the size check and the insert together, so two threads cannot both take the
     *  last free slot and open one socket past [MAX_LIVE_RELAYS]. */
    private val relaySetLock = Any()
    // Only the relay preferences / contacts collector reads and writes this snapshot.
    private var previouslyWantedRelays: Set<String> = emptySet()

    /** Every relay the settings and contacts name, or null before they are read. Written under
     *  [outboxMutex], so [queuePending] cannot add a row for a relay just after it was pruned. */
    private var wantedRelays: Set<String>? = null

    /** Decides where an event goes; see [relaysFor]. */
    @Volatile private var relayOwners = RelayOwners()

    private val _updates = MutableSharedFlow<RelayUpdate>(extraBufferCapacity = 256)
    internal val updates = _updates.asSharedFlow()
    val events = updates.mapNotNull { (it as? RelayUpdate.Event)?.event }
    // Verified events queue here and one coroutine emits them, so collectors see them in arrival
    // order. A bounded queue prevents a relay burst from consuming unbounded memory; on overflow,
    // the relay is reconnected so its active subscriptions can replay the unqueued event.
    private sealed interface InboundFrame {
        /** [bytes] is the queue reservation from [incomingEventBytes], kept from enqueue so the
         *  drainer releases exactly what was reserved instead of estimating the event again. */
        data class Event(val event: NostrEvent, val bytes: Long, val wrappedAt: Long, val wrapId: String) : InboundFrame
        data class EndOfPage(val process: suspend () -> Unit) : InboundFrame
    }

    private val inboundEvents = Channel<InboundFrame>(INBOUND_EVENT_QUEUE_CAPACITY)

    private class OutgoingEvent(
        val event: NostrEvent,
        val queueIfUndelivered: Boolean,
        val handoff: CompletableDeferred<Unit>? = null,
    )

    /** Events waiting to be gift-wrapped and sent; see [publishEvent]. Declared before [init],
     *  whose sender coroutine reads it. */
    private val outgoing = Channel<OutgoingEvent>(Channel.UNLIMITED)
    /** Wakes the sender when a relay was added, so a queueable event waiting for a target retries. */
    private val outgoingRetry = Channel<Unit>(Channel.CONFLATED)
    private val inboundQueuedBytes = java.util.concurrent.atomic.AtomicLong(0)
    private val inboundQueuedCount = java.util.concurrent.atomic.AtomicInteger(0)
    /** Set when the inbound queue overflows; every relay stops reading until the drainer catches
     *  up. Lifted by the drainer itself (see [init]) rather than on reconnect, so replaying the
     *  same burst cannot re-trigger overflow before there is room for it. Set and cleared only
     *  under [recentEventLock]: the producer sets it while the queue still holds the backlog, and
     *  the drainer re-checks under the same lock after every dequeue, so it cannot be left set
     *  with nothing queued to clear it. */
    @Volatile private var inboundBackpressured = false

    private val _relayStatus by lazy { MutableStateFlow(emptyMap<String, Boolean>()) }
    /** Maps relay URL → connected. Updated on every connect/disconnect event. */
    val relayStatus: StateFlow<Map<String, Boolean>> by lazy { _relayStatus.asStateFlow() }

    private val _relayProblems = MutableStateFlow(emptyMap<String, RelayProblem>())
    /** Maps relay URL → why it is not connected. A connected relay, or one not tried yet, has none. */
    val relayProblems: StateFlow<Map<String, RelayProblem>> = _relayProblems.asStateFlow()

    /**
     * The relay to tell a new contact to reach us on: one of our own enabled relays, preferring
     * one connected right now. The first hardcoded relay was advertised before, even when the
     * user had switched it off, so the contact then wrote to a relay we never read.
     */
    suspend fun advertisedRelay(): String {
        val settings = prefs.settings.first()
        // Normalise exactly as addRelayLocked() does, so the "is it connected right now"
        // comparison works for a restored URL that still carries a trailing slash.
        val own = enabledOwnRelayUrls(HARDCODED_RELAYS + settings.customRelays, settings.disabledRelayUrls)
        val connected = relayStatus.value.filterValues { it }.keys
        return own.firstOrNull { it in connected } ?: own.firstOrNull() ?: HARDCODED_RELAYS.first()
    }

    private val _legacySightings = MutableSharedFlow<LegacySighting>(extraBufferCapacity = LEGACY_SIGHTINGS_BUFFER)

    /** Signed old-format events addressed to us; only their author and date are kept. */
    internal val legacySightings: SharedFlow<LegacySighting> = _legacySightings

    private val _okEvents by lazy { MutableSharedFlow<String>(extraBufferCapacity = 64) }
    /** Emits Nostr event IDs that any relay accepted (OK true), or took without ever answering. */
    val okEvents: SharedFlow<String> by lazy { _okEvents }

    private val _refusedEvents = MutableSharedFlow<String>(extraBufferCapacity = 64)
    /** Emits Nostr event IDs that a relay refused for good while no other relay still has them
     *  queued or unanswered. */
    val refusedEvents: SharedFlow<String> = _refusedEvents

    /** [relayUrl] will never take [eventId]: report it unless another relay still might. */
    private suspend fun reportRefused(eventId: String, relayUrl: String) {
        val stillTrying = outboxMutex.withLock {
            relays.values.any { it.acks.isAwaiting(eventId) } ||
                pendingMessageDao.isQueuedElsewhere(eventId, relayUrl)
        }
        if (!stillTrying) _refusedEvents.emit(eventId)
    }

    private val subsLock = Any()
    private val activeSubscriptions = mutableMapOf<String, NostrFilter>()
    private var nextHistoryRequest = 0L

    private class HistoryRequest(val wireId: String, val filter: NostrFilter, sendTimeMs: Long) {
        var received = 0
        /** Oldest `created_at` delivered for this page, for paging a relay without cursors. */
        var oldestCreatedAt = Long.MAX_VALUE
        val complete get() = completedAtMs != null
        /** When the relay had sent all of its history (monotonic ms), or null before that. */
        var completedAtMs: Long? = null
        /** This request's end-of-page step is queued or done. A request has one end, so a relay
         *  that repeats EOSE cannot fill the inbound queue with them. Guarded by subsLock. */
        var endQueued = false
        /** The relay answered CLOSED: no history will come, but none was delivered either, so
         *  this request never completes a catch-up on its own (see [catchUpFinishedEverywhere]). */
        var refused = false
        /** Last time this relay sent anything for the request (monotonic ms). At first, when the
         *  request can have reached it: on a slow link that waits for what went out before. */
        var lastActivityMs = android.os.SystemClock.elapsedRealtime() + sendTimeMs
    }

    /**
     * Whether catch-up [id] is finished on every connected relay. A relay that has sent
     * nothing for [SILENT_RELAY_TIMEOUT_MS] counts as finished: one relay that never answers
     * with EOSE would otherwise keep the checkpoint from ever advancing, so every start
     * replayed the whole catch-up window. One that dropped partway through its history gets
     * [DROPPED_RELAY_TIMEOUT_MS] to come back for the rest: a restart before that must ask for it
     * again. Caller holds subsLock.
     */
    private fun catchUpFinishedEverywhere(id: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val firstCompletedAt = relays.values.mapNotNull { it.historyRequestFor(id)?.completedAtMs }.minOrNull()
        val waitedForDropped = firstCompletedAt != null && now - firstCompletedAt >= DROPPED_RELAY_TIMEOUT_MS
        return relays.values.all { relay ->
            val request = relay.historyRequestFor(id)
            if (!relay.isConnected) waitedForDropped || !relay.droppedDuringHistory(id)
            else request?.complete == true || request?.refused == true ||
                (request != null && now - request.lastActivityMs >= SILENT_RELAY_TIMEOUT_MS &&
                    !relay.isReceivingLargeMessage())
        }
    }

    private val recentEventLock = Any()
    // Per-sender dedup windows: one peer's flood can only evict its own entries, never
    // another peer's (see EventIdDedupCache). All access is serialized behind recentEventLock.
    private val dedupCache = EventIdDedupCache()
    private val processedEvents = EventIdDedupCache()
    // Gift wraps already opened (or found unopenable). Every wrap has its own one-time pubkey,
    // so they share one bucket here rather than each taking a sender slot in [dedupCache]; the
    // app event inside is deduplicated there by its real author.
    private val openedWraps = EventIdDedupCache(senderCap = OPENED_WRAPS_CAP, globalCap = OPENED_WRAPS_CAP)
    // Failed incoming events stay retryable: their ids in dedupCache and openedWraps are bypassed
    // once, and the relay is asked to replay them. Guarded by recentEventLock.
    private val retryInboundEvents = HashSet<Pair<String, String>>()
    private val retryInboundWraps = HashSet<String>()
    private var processedSinceLastSave = 0
    private val retryReplayLock = Any()
    private var retryReplayJob: Job? = null
    private var retryReplayAttempts = 0
    private val handoffLock = Any()
    private val pendingHandoffs = HashMap<String, CompletableDeferred<Unit>>()
    private val completedHandoffs = LinkedHashMap<String, CompletableDeferred<Unit>>()

    /** [saveNow]: a restart would otherwise handle the event again, as its age doesn't keep it out. */
    internal suspend fun rememberProcessed(event: NostrEvent, saveNow: Boolean = false) {
        // Heartbeats are written in batches. Their persisted timestamp and DB
        // deduplication govern replay, so never save an id ahead of that write.
        if (event.kind == NostrEventKind.HEARTBEAT || event.kind == NostrEventKind.SOS_ALERT) return
        val snapshot = synchronized(recentEventLock) {
            if (!processedEvents.record(event.pubkey, event.id)) return
            if (++processedSinceLastSave < 100 && !saveNow) return
            processedSinceLastSave = 0
            processedEvents.snapshot()
        }
        prefs.saveRecentEventIds(snapshot)
    }

    /**
     * A handler could not process [event] delivered inside [wrapId]. Release its dedup markers
     * so a relay replay can deliver it again, and ask connected relays to replay their active
     * subscriptions. The checkpoint owner must keep its sync point until the retry succeeds.
     */
    internal fun retryInbound(event: NostrEvent, wrapId: String) {
        synchronized(recentEventLock) {
            retryInboundEvents += (event.pubkey to event.id)
            if (wrapId.isNotEmpty()) retryInboundWraps += wrapId
        }
        synchronized(retryReplayLock) {
            if (retryReplayJob?.isActive == true) return
            val delayMs = minOf(
                INBOUND_RETRY_REPLAY_DELAY_MS shl retryReplayAttempts.coerceAtMost(8),
                INBOUND_RETRY_REPLAY_MAX_DELAY_MS,
            )
            retryReplayAttempts++
            retryReplayJob = scope.launch {
                delay(delayMs)
                synchronized(retryReplayLock) { retryReplayJob = null }
                resubscribeAll(restart = true)
            }
        }
    }

    /** The caller gave up on [event], delivered inside [wrapId]: no replay is asked for or let through. */
    internal fun abandonInbound(event: NostrEvent, wrapId: String) = synchronized(recentEventLock) {
        retryInboundEvents -= (event.pubkey to event.id)
        retryInboundWraps -= wrapId
    }

    /** No failed event is left, so a later failure starts again with the short retry delay. */
    internal fun inboundRecovered() {
        synchronized(retryReplayLock) { retryReplayAttempts = 0 }
    }

    /** Caller holds [recentEventLock]. */
    private fun isKnownInboundLocked(event: NostrEvent): Boolean =
        (event.pubkey to event.id) !in retryInboundEvents && dedupCache.isKnown(event.pubkey, event.id)

    /**
     * When connectivity returns, kick every relay to reconnect at once instead of waiting
     * out its exponential backoff (up to 5 min): after a tunnel/airplane-mode gap the
     * backoff timer would otherwise leave the app silent long after the network is back.
     * A no-op unless we are in connected mode; each relay's own guards drop the call if it
     * is already connected/connecting, so this can't stampede duplicate sockets.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = currentNetwork
            currentNetwork = network
            isOnline = true
            if (!isStarted) return
            if (previous != null && previous != network) {
                // The default network changed (e.g. Wi-Fi -> cellular). Sockets opened on the
                // old network are dead or about to be, but stay "connected" until a ping goes
                // unanswered; reopen them on the new network now so inbound delivery doesn't
                // stall until then.
                Log.d(TAG, "Default network changed; reopening relay connections")
                relays.values.forEach { it.recycle() }
            } else {
                Log.d(TAG, "Network available; nudging relays to reconnect")
                relays.values.forEach { it.reconnectNow() }
            }
        }

        override fun onLost(network: Network) {
            // Only the loss of the network we are currently using means we are offline. On a
            // Wi-Fi -> cellular handover the new default can be reported available before the
            // old one is reported lost; clearing the flag then would leave the app thinking it
            // is offline (and skipping every heartbeat) until the next network change.
            if (currentNetwork != null && currentNetwork != network) return
            currentNetwork = null
            isOnline = false
            Log.d(TAG, "Network lost")
            // A relay still connected here reports its own failure once its socket dies.
            relays.values.forEach { if (!it.isConnected) it.reportProblem(RelayProblem(RelayDownReason.OFFLINE)) }
        }
    }

    /** The default network last reported available; see [networkCallback]. */
    @Volatile private var currentNetwork: Network? = null

    /** True once [networkCallback] is registered, so [isOnline] can be trusted to gate
     *  reconnect attempts. If registration failed, connection attempts are never gated. */
    @Volatile private var networkMonitored = false

    /** Whether a connection attempt can possibly succeed right now. While offline, every
     *  attempt is a wasted wake-up: the network callback reconnects every relay as soon as
     *  connectivity returns, so retries are parked until then. */
    private fun canAttemptConnection(): Boolean = !networkMonitored || isOnline

    init {
        scope.launch {
            // A queueable event that has no relay target yet stays at the head, preserving order.
            val waiting = ArrayDeque<OutgoingEvent>()
            while (true) {
                val next = waiting.firstOrNull() ?: outgoing.receive().also { waiting.addLast(it) }
                // One bad event must not end the loop: nothing would be sent again.
                val outcome = try {
                    publishNow(next.event, next.queueIfUndelivered, tracked = next.handoff != null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Could not send kind ${next.event.kind}: ${e.javaClass.simpleName}")
                    settleHandoff(next, e)
                    PublishOutcome.DONE
                }
                when (outcome) {
                    PublishOutcome.DONE -> {
                        waiting.removeFirst()
                        settleHandoff(next, null)
                    }
                    PublishOutcome.NOT_HANDED_OFF -> {
                        waiting.removeFirst()
                        settleHandoff(next, IllegalStateException("No relay target is ready"))
                    }
                    PublishOutcome.RETRY_LATER -> {
                        withTimeoutOrNull(OUTGOING_RETRY_WAIT_MS) { outgoingRetry.receive() }
                    }
                }
            }
        }
        scope.launch {
            for (frame in inboundEvents) {
                if (frame is InboundFrame.Event) {
                    // Release the reservation as the event leaves the queue.
                    inboundQueuedBytes.addAndGet(-frame.bytes)
                    inboundQueuedCount.decrementAndGet()
                }
                // Checked for every frame, not only events: a page end that found the queue full
                // pauses reading too, and while it is paused no event arrives to resume it.
                val resume = synchronized(recentEventLock) {
                    if (inboundBackpressured &&
                        inboundQueuedBytes.get() <= INBOUND_EVENT_QUEUE_RESUME_BYTES &&
                        inboundQueuedCount.get() <= INBOUND_EVENT_QUEUE_RESUME_COUNT
                    ) {
                        inboundBackpressured = false
                        true
                    } else false
                }
                // Events the recovering connection delivered while reading was paused were
                // skipped, so ask every connected relay for them again.
                if (resume) resubscribeAll()
                when (frame) {
                    is InboundFrame.Event -> _updates.emit(RelayUpdate.Event(frame.event, frame.wrappedAt, frame.wrapId))
                    // This loop is the only consumer of the inbound queue: if one page step
                    // threw, the loop would end, the queue would fill, and no relay event
                    // would be delivered again until the process restarted.
                    is InboundFrame.EndOfPage -> try {
                        frame.process()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "History page step failed", e)
                    }
                }
            }
        }
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                cm.registerDefaultNetworkCallback(networkCallback)
                networkMonitored = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback", e)
        }
        // Without a connectivity callback there is no network event to flip isOnline later;
        // assume online so HeartbeatService's isOnline gate cannot block broadcasts forever.
        if (!networkMonitored) isOnline = true
        scope.launch {
            val persisted = prefs.getRecentEventIds()
            if (persisted.isNotEmpty()) {
                synchronized(recentEventLock) { dedupCache.addRestored(persisted) }
            }
        }
        scope.launch {
            // The live connection set combines the hardcoded relays and the user's custom
            // relays, filtered by their individual enabled status. Peers' invite relays
            // are always added so contacts stay reachable.
            val peerRelaysFlow = peerDao.getAllPeers()
                .map { peers -> peers.map { it.publicKeyHex.lowercase() to it.relayUrl.trimEnd('/') } }
                .distinctUntilChanged()
            val relayPrefsFlow = prefs.settings
                .map { s -> s.disabledRelayUrls to s.customRelays }
                .distinctUntilChanged()
            combine(peerRelaysFlow, relayPrefsFlow) { peerRelays, (disabled, custom) ->
                val enabled = enabledOwnRelayUrls(HARDCODED_RELAYS + custom, disabled)
                relayOwners = RelayOwners(enabled.toSet(), peerRelays.toMap())
                val wanted = wantedRelayUrls(enabled, peerRelays.map { (_, relay) -> relay })
                // Both lists travel together: the live set is capped, the wanted set is not, so
                // a removal can tell a relay dropped by the cap from one that is truly gone.
                liveRelayUrls(wanted) to wanted.toSet()
            }.distinctUntilChanged().collect { (live, wanted) ->
                updateRelays(live, wanted)
            }
        }
    }

    /**
     * Makes the live set equal [live]. Removals and additions happen in one locked step, so a
     * direct [connect] waiting on the same lock cannot take the slot a configured relay just
     * freed: by the time it runs, the whole selected set is already in place.
     */
    private suspend fun updateRelays(live: List<String>, wanted: Set<String>) {
        val added = mutableListOf<RelayConnection>()
        val removed = mutableListOf<String>()
        synchronized(relaySetLock) {
            val plan = planRelayReconcile(relays.keys.toList(), live)
            plan.remove.forEach { url ->
                relays.remove(url)?.disconnect(keepOutbox = url in wanted)
                _relayStatus.update { it - url }
                _relayProblems.update { it - url }
                removed.add(url)
            }
            plan.add.forEach { url -> addRelayLocked(url)?.let { added.add(it) } }
        }
        if (isStarted) added.forEach { it.connect() }

        // A cap-evicted relay may disappear from the wanted set on a later emission, after
        // it has already left the live set. Prune that transition as well.
        val obsolete = relaysToPrune(previouslyWantedRelays, removed, wanted)
        try {
            outboxMutex.withLock {
                wantedRelays = wanted
                obsolete.forEach { url -> pendingMessageDao.deleteForRelay(url) }
            }
            previouslyWantedRelays = wanted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prune outbox rows for removed relays", e)
        }
        wakeOutgoing()
    }

    /**
     * Adds [url] to the live set, or returns the connection already tracked for it. Returns null
     * when there is no free slot: every entry costs a socket and a keep-alive ping, and relay
     * URLs also arrive from invites and peers, so the cap must hold here too and not only in
     * [liveRelayUrls]. A refused relay is simply not connected; events for its contact are
     * then published to every live relay, so one that shares any is still reached.
     */
    private fun addRelay(url: String): RelayConnection? = synchronized(relaySetLock) {
        addRelayLocked(url)
    }

    /** [addRelay] without taking the lock; the caller holds [relaySetLock]. */
    private fun addRelayLocked(url: String): RelayConnection? {
        relays[url]?.let { return it }
        if (!hasRelaySlot(relays.size)) {
            Log.w(TAG, "Relay cap of $MAX_LIVE_RELAYS reached; not connecting to ${relayLogHost(url)}")
            return null
        }
        val conn = RelayConnection(url)
        relays[url] = conn
        _relayStatus.update { it + (url to false) }
        return conn
    }

    fun connect() {
        isStarted = true
        startKeepAlive()
        relays.values.forEach { it.connect() }
    }

    private val keepAliveStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Probe every connected relay on one shared timer, so all keep-alive traffic leaves in a
     * single burst (one radio wake-up) rather than on each socket's own schedule. The
     * coroutine's delay, like a WebSocket ping timer, does not run while the CPU sleeps;
     * [onDeviceAwake] stands in for it then.
     */
    private fun startKeepAlive() {
        if (!keepAliveStarted.compareAndSet(false, true)) return
        scope.launch {
            while (true) {
                delay(untilKeepAliveMs(KEEPALIVE_INTERVAL_MS).coerceAtLeast(1_000L).milliseconds)
                keepAliveIfDue(KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    private val keepAliveLock = Any()
    private var lastTickElapsedMs = android.os.SystemClock.elapsedRealtime()
    private var lastTickUptimeMs = android.os.SystemClock.uptimeMillis()

    private fun untilKeepAliveMs(intervalMs: Long): Long = synchronized(keepAliveLock) {
        keepAliveDelayMs(
            intervalMs,
            sinceTickElapsedMs = android.os.SystemClock.elapsedRealtime() - lastTickElapsedMs,
            sinceTickUptimeMs = android.os.SystemClock.uptimeMillis() - lastTickUptimeMs,
        )
    }

    private fun keepAliveIfDue(intervalMs: Long) {
        synchronized(keepAliveLock) {
            if (untilKeepAliveMs(intervalMs) > 0L) return
            lastTickElapsedMs = android.os.SystemClock.elapsedRealtime()
            lastTickUptimeMs = android.os.SystemClock.uptimeMillis()
        }
        keepAliveTick()
    }

    /**
     * The location service woke the phone. The timers here stand still while it sleeps, so a
     * connection that died unnoticed would go on swallowing contacts' positions, and the alerts
     * they raise, for hours. Checks the connections and makes the reconnects that are overdue.
     */
    fun onDeviceAwake() {
        if (!isStarted) return
        scope.launch {
            relays.values.forEach { it.reconnectIfOverdue() }
            keepAliveIfDue(KEEPALIVE_ASLEEP_INTERVAL_MS)
        }
    }

    /** One keep-alive step for every relay. */
    internal fun keepAliveTick() {
        relays.values.forEach { relay ->
            try {
                relay.keepAliveTick()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Keep-alive tick failed for ${relayLogHost(relay.url)}", e)
            }
        }
    }

    /**
     * Connect to [url] now, e.g. to reach a peer on its own relay. Bound by [MAX_LIVE_RELAYS]:
     * a request past the cap is refused instead of opening one more socket, so repeated invite
     * and role-change replies cannot grow the live set without limit.
     */
    fun connect(url: String) {
        val normalized = url.trimEnd('/')
        if (!isValidRelayUrl(normalized)) return
        val conn = addRelay(normalized) ?: return
        wakeOutgoing()
        if (isStarted) {
            conn.connect()
        }
    }

    private enum class PublishOutcome {
        /** Delivered to the relay client, stored for retry, or cannot ever be sent. */
        DONE,
        /** Queueable, but relay selection has not provided a target yet: keep it in memory. */
        RETRY_LATER,
        /** A tracked event could not be handed off: its owner must keep its stored copy. */
        NOT_HANDED_OFF,
    }

    /**
     * Publish [event] to our own relays and its recipient's (see [relaysFor]). Undeliverable events
     * are queued for a later flush unless [queueIfUndelivered] is false - used for ephemeral signals
     * (typing, live-view requests, live-only locations) that are worthless by the time a connection
     * returns and would only bloat the outbox.
     *
     * With [trackHandoff] the caller can await [awaitPublished] and keep its own durable copy until
     * the relay client has stored the outbox rows or finished sending the event.
     */
    fun publishEvent(event: NostrEvent, queueIfUndelivered: Boolean = true, trackHandoff: Boolean = false) {
        // Sealing and wrapping take two encryptions and two signatures, too slow for the main
        // thread with a media payload, so they run in [init]'s single sender. One consumer keeps
        // events in the order they were published.
        val handoff = if (trackHandoff) CompletableDeferred<Unit>() else null
        if (handoff != null) synchronized(handoffLock) { pendingHandoffs[event.id] = handoff }
        val item = OutgoingEvent(event, queueIfUndelivered, handoff)
        if (outgoing.trySend(item).isFailure) settleHandoff(item, IllegalStateException("Sender stopped"))
    }

    /** Waits until the relay client has taken durable responsibility for [eventId], or throws. */
    internal suspend fun awaitPublished(eventId: String) {
        val handoff = synchronized(handoffLock) {
            pendingHandoffs[eventId] ?: completedHandoffs[eventId]
        } ?: throw IllegalStateException("No hand-off for event $eventId")
        handoff.await()
    }

    private fun settleHandoff(item: OutgoingEvent, failure: Throwable?) {
        val handoff = item.handoff ?: return
        if (failure == null) handoff.complete(Unit) else handoff.completeExceptionally(failure)
        val id = item.event.id
        synchronized(handoffLock) {
            if (pendingHandoffs[id] === handoff) pendingHandoffs.remove(id)
            completedHandoffs.remove(id)
            completedHandoffs[id] = handoff
            if (completedHandoffs.size > COMPLETED_HANDOFFS_MAX) {
                val iterator = completedHandoffs.entries.iterator()
                while (completedHandoffs.size > COMPLETED_HANDOFFS_MAX && iterator.hasNext()) {
                    val _ = iterator.next()
                    iterator.remove()
                }
            }
        }
    }

    private fun wakeOutgoing() {
        outgoingRetry.trySend(Unit)
    }

    private suspend fun publishNow(
        event: NostrEvent,
        queueIfUndelivered: Boolean,
        tracked: Boolean,
    ): PublishOutcome {
        val recipient = GiftWrap.recipientOf(event)
        if (recipient == null) {
            Log.w(TAG, "Not sending kind ${event.kind}: it names no recipient to wrap it for")
            return PublishOutcome.DONE
        }
        val targets = relaysFor(recipient, relays.keys.toList(), relayOwners)
        if (targets.isEmpty()) {
            return when {
                !queueIfUndelivered -> PublishOutcome.DONE
                // Keep a fire-and-forget event in memory until a target appears. A tracked owner
                // already has its own durable copy and keeps it when told the hand-off failed.
                tracked -> PublishOutcome.NOT_HANDED_OFF
                else -> PublishOutcome.RETRY_LATER
            }
        }
        val frame = eventFrame(event)
        val wrap = when (val outcome = wrapForRelay(event, ephemeral = !queueIfUndelivered)) {
            is WrapOutcome.Ready -> outcome.wrap
            WrapOutcome.Impossible -> return PublishOutcome.DONE
            WrapOutcome.KeyUnavailable -> {
                // queueForRetry stores the row before it returns, so the caller may drop its copy.
                if (queueIfUndelivered) targets.forEach { queueForRetry(it, listOf(frame)) }
                return PublishOutcome.DONE
            }
        }
        // An event can wait here while earlier ones are wrapped, and the user can remove its
        // contact meanwhile. Check under the outbox lock, as [queuePending] does, so it cannot
        // reach a relay after [purgeQueuedFor] ran; the removal notices stay exempt.
        return outboxMutex.withLock {
            if (removedRecipients.blocks(frame) { peerDao.getPeer(it) != null }) {
                Log.d(TAG, "Dropped an outgoing event for a removed contact")
                return@withLock PublishOutcome.DONE
            }
            val needsRows = queueIfUndelivered && outlivesProcess(event.kind)
            val rows = if (needsRows) storeUnsent(targets, frame) else emptyMap()
            sendEvent(targets, wrap, frame, event.id, queueIfUndelivered, rows)
            if (tracked && needsRows && rows.size != targets.size) {
                PublishOutcome.NOT_HANDED_OFF
            } else {
                PublishOutcome.DONE
            }
        }
    }

    /** The outbox row per relay for an event about to be sent, so it still goes out if the app dies
     *  before the relay answers. The caller holds [outboxMutex]. */
    private suspend fun storeUnsent(targets: Set<String>, frame: String): Map<String, Long> = buildMap {
        for (url in targets) try {
            insertPending(url, frame)?.let { put(url, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Out of storage, say. It can still be sent.
            Log.w(TAG, "Could not store an event before sending it", e)
        }
    }

    /** `["EVENT", event]`. The outbox keeps the app event in this form, unwrapped, so its kind
     *  and recipient stay readable for trimming and purging; it is wrapped again when sent. */
    private fun eventFrame(event: NostrEvent): String = buildJsonArray {
        add(JsonPrimitive("EVENT"))
        add(json.encodeToJsonElement(event))
    }.toString()

    /** [event] in a fresh NIP-59 gift wrap for its recipient, or why there is none. */
    private suspend fun wrapForRelay(event: NostrEvent, ephemeral: Boolean): WrapOutcome {
        return wrapOutcome(event, keyManager.storedKeypair()) { recipient, privHex ->
            GiftWrap.wrap(event, recipient, privHex, crypto, ephemeral)
        }
    }

    fun subscribe(subscriptionId: String, filter: NostrFilter) {
        synchronized(subsLock) {
            activeSubscriptions[subscriptionId] = filter
            relays.values.forEach { relay ->
                relay.forgetLiveProgress(subscriptionId)
                if (relay.isConnected) relay.sendSubscription(subscriptionId, filter)
                else relay.ensureConnecting()
            }
        }
    }

    private fun requestFrame(subscriptionId: String, filter: NostrFilter): String =
        buildJsonArray {
            add(JsonPrimitive("REQ"))
            add(JsonPrimitive(subscriptionId))
            add(json.encodeToJsonElement(filter))
        }.toString()

    private fun closeFrame(subscriptionId: String): String = buildJsonArray {
        add(JsonPrimitive("CLOSE"))
        add(JsonPrimitive(subscriptionId))
    }.toString()

    /** Re-send every active subscription so connected relays replay from their stored history. */
    private fun resubscribeAll(restart: Boolean = false) {
        relays.values.forEach { relay ->
            if (relay.isConnected) {
                if (restart) relay.replaySubscriptionsFromStart() else relay.replaySubscriptions()
            }
        }
    }

    /** Sends [wrap] to the relays in [targets]. [frame] is the unwrapped event the outbox keeps
     *  for a relay that is offline or loses it; [innerId] is that event's own id. [rows] are the
     *  outbox rows it already has: a relay that doesn't take it now gets it on the next connection. */
    private fun sendEvent(
        targets: Set<String>, wrap: NostrEvent, frame: String, innerId: String, queueIfUndelivered: Boolean,
        rows: Map<String, Long>
    ) {
        val wire = eventFrame(wrap)
        val disconnectedRelays = mutableListOf<RelayConnection>()

        relays.values.filter { it.url in targets }.forEach { relay ->
            val row = rows[relay.url]
            if (relay.isConnected) {
                // Queueable events stay tracked until the relay's OK, so a socket that dies
                // after buffering the frame re-queues them instead of losing them.
                val success = if (queueIfUndelivered) {
                    relay.sendTracked(wrap.id, wire, frame, innerId, row)
                } else {
                    relay.send(wire)
                }
                if (!success) {
                    if (queueIfUndelivered && row == null) scope.launch { queueForRetry(relay.url, listOf(frame)) }
                    relay.scheduleReconnect()
                }
            } else {
                if (queueIfUndelivered && row == null) {
                    disconnectedRelays.add(relay)
                }
                relay.ensureConnecting()
            }
        }

        if (disconnectedRelays.isNotEmpty()) {
            scope.launch {
                disconnectedRelays.forEach { relay -> queueForRetry(relay.url, listOf(frame)) }
            }
        }
    }

    /** Queue events that did not reach [relayUrl], and flush again if it is connected by then:
     *  the flush made on connecting may have read the outbox before these rows were in it. */
    private suspend fun queueForRetry(relayUrl: String, frames: List<String>) = queueThenFlush(
        frames = frames,
        queue = { queuePending(relayUrl, it) },
        // Looked up after queueing, so a connection that replaced the old one is found too.
        isConnected = { relays[relayUrl]?.isConnected == true },
        flush = { relays[relayUrl]?.let(::flushPendingTo) }
    )

    /** Persist a failed/offline event for later flush, then bound the heartbeat backlog
     *  (age + count) so location beats can't grow the table without end
     *  while offline. SOS alerts have their own bounds; queued messages are left untouched. */
    private suspend fun queuePending(relayUrl: String, msg: String) {
        val _ = outboxMutex.withLock { insertPending(relayUrl, msg) }
    }

    /** [queuePending] without the lock; the caller holds [outboxMutex]. Returns the row's id, or null
     *  if the event is no longer wanted. */
    private suspend fun insertPending(relayUrl: String, msg: String): Long? {
        if (removedRecipients.blocks(msg) { peerDao.getPeer(it) != null }) {
            Log.d(TAG, "Dropped a queued event for a removed contact")
            return null
        }
        // The live set too: a relay can be connected for a reply before it is in the wanted set.
        if (wantedRelays?.contains(relayUrl) == false && !relays.containsKey(relayUrl)) {
            Log.d(TAG, "Dropped a queued event for a removed relay")
            return null
        }
        val row = pendingMessageDao.insert(PendingMessageEntity(relayUrl = relayUrl, content = msg))
        val now = System.currentTimeMillis()
        pendingMessageDao.deleteStaleHeartbeats(relayUrl, HEARTBEAT_QUEUE_PATTERN, now - HEARTBEAT_QUEUE_MAX_AGE_MS)
        pendingMessageDao.deleteStaleHeartbeats(relayUrl, SOS_QUEUE_PATTERN, now - SOS_QUEUE_MAX_AGE_MS)
        pendingMessageDao.capHeartbeats(relayUrl, HEARTBEAT_QUEUE_PATTERN, HEARTBEAT_QUEUE_MAX_PER_RELAY)
        pendingMessageDao.capHeartbeats(relayUrl, SOS_QUEUE_PATTERN, SOS_QUEUE_MAX_PER_RELAY)
        return row
    }

    /**
     * Drop every queued event addressed to [pubkey] - a contact the user has just removed - and
     * keep the three control events that tell that contact the relationship ended: PEER_REMOVED
     * and the two deletion requests, which a removal queues just before this purge runs. Holds
     * [outboxMutex] so a send that fails at the same moment cannot queue a row for them after it.
     */
    suspend fun purgeQueuedFor(pubkey: String) {
        outboxMutex.withLock {
            // Before the delete: an insert that waits for this lock must see the contact as gone.
            removedRecipients.remove(pubkey)
            pendingMessageDao.deleteForPubkey(
                pubkey = pubkey,
                keepPeerRemoved = PendingMessageDao.kindPattern(NostrEventKind.PEER_REMOVED),
                keepDeleteMessages = PendingMessageDao.kindPattern(NostrEventKind.DELETE_MY_MESSAGES),
                keepDeleteLocation = PendingMessageDao.kindPattern(NostrEventKind.DELETE_MY_LOCATION)
            )
        }
    }

    /**
     * Force a retry of every queued message right now: flushes pending events to
     * connected relays (deleting rows after acknowledgement) and kicks disconnected relays to
     * reconnect immediately, which flushes their queue when the socket opens.
     * Exposed for the Queued Messages settings screen's "Flush now" action.
     */
    fun flushAllPending() {
        relays.values.forEach { relay ->
            if (relay.isConnected) {
                relay.acks.resetRetries()
                flushPendingTo(relay)
            } else {
                relay.reconnectNow()
            }
        }
    }

    private fun flushPendingTo(relay: RelayConnection) {
        scope.launch {
            relay.flushMutex.withLock {
                // Release expired row reservations before reading the batch. Ordinary
                // timeout cleanup deletes rows and would race the requested retry.
                relay.acks.releaseTimedOutRows(android.os.SystemClock.elapsedRealtime())
                pendingMessageDao.flushPendingBatch(
                    rowIds = pendingMessageDao.getSendOrder(relay.url, SOS_QUEUE_PATTERN),
                    outboxMutex = outboxMutex,
                    skip = relay.acks::holdsRow,
                    // Outside the outbox lock: waiting for OKs must not hold up queueing.
                    beforeSend = relay::awaitOutboxWindow
                ) { entity ->
                    val event = eventOf(entity.content)
                        ?.takeUnless { isExpired(it, System.currentTimeMillis() / 1000L) }
                    if (event == null) {
                        // Unreadable or expired: no later flush can send it either.
                        pendingMessageDao.delete(entity)
                        return@flushPendingBatch true
                    }
                    when (val outcome = wrapForRelay(event, ephemeral = false)) {
                        // The row is deleted once the relay answers OK.
                        is WrapOutcome.Ready -> relay.sendTracked(
                            outcome.wrap.id, eventFrame(outcome.wrap), entity.content, event.id, entity.id
                        )
                        WrapOutcome.Impossible -> {
                            pendingMessageDao.delete(entity)
                            true
                        }
                        // Nothing can be sealed right now: keep every row and try again shortly.
                        WrapOutcome.KeyUnavailable -> {
                            relay.scheduleOutboxRetry()
                            false
                        }
                    }
                }
            }
        }
    }

    /** The event in a queued `["EVENT", {...}]` frame, or null if it can't be read. */
    private fun eventOf(message: String): NostrEvent? = try {
        ((json.parseToJsonElement(message) as? JsonArray)?.getOrNull(1) as? JsonObject)
            ?.let { json.decodeFromJsonElement<NostrEvent>(it) }
    } catch (_: Exception) { null }

    private inner class RelayConnection(val url: String) {
        private val logHost = relayLogHost(url)
        // Protected by subsLock. A unique wire id keeps queued replies for an old
        // page from completing or advancing a request sent after reconnect/replay.
        private val historyRequests = mutableMapOf<String, HistoryRequest>()

        fun sendSubscription(id: String, filter: NostrFilter) {
            if (filter.historyPage == null) {
                // Not replayed until this REQ's own EOSE, so progress stops advancing meanwhile.
                liveSynced.remove(id)
                send(requestFrame(id, resumedLiveFilter(filter, liveResumeAt[id])))
                return
            }
            historyRequests[id]?.let { send(closeFrame(it.wireId)) }
            val wireId = "$HISTORY_SUBSCRIPTION_PREFIX${++nextHistoryRequest}"
            val request = HistoryRequest(wireId, filter, acks.sendTimeMs())
            historyRequests[id] = request
            send(requestFrame(request.wireId, filter))
        }

        fun replaySubscriptions() = replay(forceStart = false)

        /** Replays from each subscription's original filter, ignoring any resume or page cursor. */
        fun replaySubscriptionsFromStart() = replay(forceStart = true)

        private fun replay(forceStart: Boolean) = synchronized(subsLock) {
            // A reconnect must also replay from the start while a failed event still awaits retry,
            // so its page or resume cursor cannot skip past it.
            val restart = forceStart || synchronized(recentEventLock) {
                retryInboundEvents.isNotEmpty() || retryInboundWraps.isNotEmpty()
            }
            activeSubscriptions.forEach { (id, filter) ->
                if (restart) {
                    forgetLiveProgress(id)
                    sendSubscription(id, filter)
                } else {
                    sendSubscription(id, historyRequests[id]?.filter ?: filter)
                }
            }
        }

        // Live (non-history) subscriptions: which ones this socket has replayed in full (EOSE)
        // since their last REQ, and for each, the wall-clock second up to which this relay is known
        // to have delivered everything. A reconnect then asks only from there (see
        // [resumedLiveFilter]) instead of from the subscription's original start: a process that
        // had run for a week re-downloaded a week of events on every network handover. Kept across
        // connections; guarded by subsLock.
        private val liveSynced = mutableSetOf<String>()
        private val liveResumeAt = mutableMapOf<String, Long>()

        /** Subscription [id] was replaced or closed: its next REQ starts from its own filter. */
        fun forgetLiveProgress(id: String) {
            liveSynced.remove(id)
            liveResumeAt.remove(id)
        }

        /** Everything this socket sent before now has been handled. */
        private fun markLiveDelivered() = synchronized(subsLock) {
            if (liveSynced.isEmpty()) return@synchronized
            val nowSec = System.currentTimeMillis() / 1000L
            liveSynced.forEach { liveResumeAt[it] = nowSec }
        }

        /** An event from this socket was dropped and must be replayed: progress stops here, and
         *  later frames on this connection can't move it past the dropped event. */
        private fun stopLiveProgress() = synchronized(subsLock) { liveSynced.clear() }

        /** The relay finished replaying [subId]; if it is a live subscription, its progress counts
         *  from now. */
        private fun liveSubscriptionSynced(subId: String) = synchronized(subsLock) {
            if (activeSubscriptions[subId]?.historyPage == null && subId in activeSubscriptions) {
                liveSynced += subId
                liveResumeAt[subId] = System.currentTimeMillis() / 1000L
            }
        }

        /** This relay's history request for subscription [id]; caller holds subsLock. */
        fun historyRequestFor(id: String): HistoryRequest? = historyRequests[id]

        /** Whether the last connection closed after this relay began sending its history for [id]
         *  and before the end of it; caller holds subsLock. */
        fun droppedDuringHistory(id: String): Boolean {
            val request = historyRequests[id] ?: return false
            if (request.complete || request.refused) return false
            // A filter other than the subscription's own asks for a later page.
            return request.received > 0 || request.filter != activeSubscriptions[id] || closedMidMessage
        }

        /** Notes how far back page [wireId] reaches, from an event that is genuine: a made-up date
         *  would send the next page past everything in between. */
        private fun noteHistoryDate(wireId: String, wrap: NostrEvent) {
            if (!wireId.startsWith(HISTORY_SUBSCRIPTION_PREFIX)) return
            synchronized(subsLock) {
                historyRequests.values.firstOrNull { it.wireId == wireId }?.let {
                    it.oldestCreatedAt = minOf(it.oldestCreatedAt, wrap.createdAt)
                }
            }
        }

        private fun endOfPage(socket: WebSocket, wireId: String, page: HistoryPage?, unreadablePage: Boolean) {
            val (id, request) = synchronized(subsLock) {
                historyRequests.entries.firstOrNull { it.value.wireId == wireId && !it.value.endQueued }
                    ?.toPair()
                    ?.also { (_, request) -> request.endQueued = true }
            } ?: return
            val cursor = page?.before
            val hasContinuation = cursor != null || unreadablePage
            val frame = InboundFrame.EndOfPage {
                // Bound continuation traffic and let the ordered consumer catch up before
                // requesting another page. Each continuation uses CLOSE plus REQ.
                if (hasContinuation) delay(50)
                val done = synchronized(subsLock) {
                    if (webSocket !== socket || historyRequests[id] !== request || inboundBackpressured) {
                        return@synchronized false
                    }
                    if (!hasContinuation) {
                        if (request.complete) return@synchronized false
                        if (page == null && request.received >= LEGACY_CATCH_UP_LIMIT) {
                            // A relay without cursors sent a full page of the newest events. Every
                            // kind now shares one catch-up, so a week of location updates alone can
                            // fill it: ask for the next page back with NIP-01 `until`, from the
                            // oldest event so far (inclusive, so a shared second is not skipped).
                            // A full page that leads no further back may hide older events, so the
                            // request stays incomplete: the checkpoint keeps its place and the
                            // next catch-up asks for the gap again.
                            legacyNextPage(request.filter, request.oldestCreatedAt)?.let { sendSubscription(id, it) }
                            return@synchronized false
                        }
                        request.completedAtMs = android.os.SystemClock.elapsedRealtime()
                        val finished = catchUpFinishedEverywhere(id)
                        if (!finished) {
                            // Re-check after the silent-relay timeout, and keep re-checking while
                            // this request is still current: one check could still see a relay
                            // that has not been silent long enough or has no request yet, leaving
                            // the checkpoint stuck for good.
                            scope.launch {
                                while (true) {
                                    delay(SILENT_RELAY_TIMEOUT_MS + 1_000L)
                                    val done = synchronized(subsLock) {
                                        when {
                                            historyRequests[id] !== request -> null
                                            catchUpFinishedEverywhere(id) -> true
                                            else -> false
                                        }
                                    }
                                    if (done == null) return@launch
                                    if (done) {
                                        queueCatchUpComplete(id, request)
                                        return@launch
                                    }
                                }
                            }
                        }
                        return@synchronized finished
                    }
                    // Without a next page the request stays incomplete, as for a relay without
                    // cursors: the next catch-up asks for the rest again.
                    cursorNextPage(request.filter, cursor, request.oldestCreatedAt)
                        ?.let { sendSubscription(id, it) }
                    false
                }
                if (done) _updates.emit(RelayUpdate.CatchUpComplete(id))
            }
            synchronized(recentEventLock) {
                if (inboundEvents.trySend(frame).isFailure) {
                    inboundBackpressured = true
                    socket.close(1013, "Inbound event queue full")
                }
            }
        }

        /**
         * Reports catch-up [id] complete once every event queued before now has been emitted: the
         * checkpoint must not move past one still waiting. Dropped if [request] has been replaced by
         * then, or events are being skipped; the request that replaces it reports its own end.
         */
        private suspend fun queueCatchUpComplete(id: String, request: HistoryRequest) {
            inboundEvents.send(InboundFrame.EndOfPage {
                val finished = synchronized(subsLock) {
                    historyRequests[id] === request && !inboundBackpressured && catchUpFinishedEverywhere(id)
                }
                if (finished) _updates.emit(RelayUpdate.CatchUpComplete(id))
            })
        }

        /**
         * The relay refused catch-up page [wireId] with CLOSED. Nothing more will come from it, so
         * it stops holding back relays that did deliver their history, but a refusal is not a
         * replay: it never advances the checkpoint by itself. Catch-up completes only when some
         * relay actually finished, so the next start still asks for the gap if none did.
         */
        private fun historyRefused(socket: WebSocket, wireId: String) {
            val (id, request) = synchronized(subsLock) {
                if (webSocket !== socket) return
                val (id, request) = historyRequests.entries
                    .firstOrNull { it.value.wireId == wireId }?.toPair() ?: return
                request.refused = true
                val delivered = relays.values.any { it.historyRequestFor(id)?.complete == true }
                if (!delivered || !catchUpFinishedEverywhere(id)) return
                id to request
            }
            scope.launch { queueCatchUpComplete(id, request) }
        }

        val flushMutex = Mutex()
        val acks = OutboxAckTracker(OUTBOX_ACK_TIMEOUT_MS)
        /** Id of the NIP-42 AUTH event last sent on the current socket, awaiting its OK. */
        @Volatile private var pendingAuthId: String? = null
        // Outbox retry after a transient rejection; see [scheduleOutboxRetry].
        private val outboxRetryLock = Any()
        private var outboxRetryJob: Job? = null
        private var outboxRetryAttempts = 0
        /** Monotonic time (elapsedRealtime) before which a flush must not send. */
        @Volatile private var outboxPausedUntilMs = 0L

        /**
         * Called by a flush before each row: waits until fewer than [OUTBOX_FLUSH_WINDOW] events
         * await the relay's OK. Returns false - ending this flush - when the socket is gone or
         * the relay asked us to back off; [scheduleOutboxRetry] then flushes again later.
         */
        suspend fun awaitOutboxWindow(): Boolean {
            while (true) {
                if (removed || !isConnected ||
                    android.os.SystemClock.elapsedRealtime() < outboxPausedUntilMs) return false
                removeExpiredAcks()
                // Rows the relay never answered would otherwise fill the window, and this flush
                // would wait here, polling, until the socket closed. They stay in the outbox.
                acks.releaseTimedOutRows(android.os.SystemClock.elapsedRealtime())
                if (acks.inFlightCount() < OUTBOX_FLUSH_WINDOW) return true
                delay(OUTBOX_WINDOW_POLL_MS)
            }
        }

        /**
         * The relay refused an event for now (rate-limited:, error:, auth-required:), or the
         * identity key can't be read right now to wrap one. Pause the
         * flush and flush again after a backoff - 5 s doubling to 5 min, reset by the next
         * accepted event - so the refused rows go out without waiting for a reconnect, and a
         * throttled flush stops sending into the limit instead of being disconnected for it.
         */
        fun scheduleOutboxRetry() {
            if (removed) return
            synchronized(outboxRetryLock) {
                // One retry at a time; refusals of rows already sent are picked up by it.
                if (outboxRetryJob?.isActive == true) return
                val waitMs = minOf(OUTBOX_RETRY_BASE_MS shl outboxRetryAttempts.coerceAtMost(6), OUTBOX_RETRY_MAX_MS)
                outboxRetryAttempts++
                outboxPausedUntilMs = android.os.SystemClock.elapsedRealtime() + waitMs
                outboxRetryJob = scope.launch {
                    delay(waitMs.milliseconds)
                    synchronized(outboxRetryLock) { outboxRetryJob = null }
                    if (!removed && isConnected) flushPendingTo(this@RelayConnection)
                }
            }
        }

        /** Clear any outbox pause: a new socket (fresh relay allowance) or a completed AUTH. */
        private fun resetOutboxRetry() {
            synchronized(outboxRetryLock) {
                outboxRetryJob?.cancel()
                outboxRetryJob = null
                outboxRetryAttempts = 0
                outboxPausedUntilMs = 0L
            }
        }

        private val authAnswerer = ChallengeAnswerer<WebSocket>(scope, AUTH_MIN_INTERVAL_MS) { socket, challenge ->
            try {
                authenticate(socket, challenge)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not answer AUTH from $logHost: ${e.javaClass.simpleName}")
                false
            }
        }

        /**
         * NIP-42: answer the relay's [challenge] with a signed kind-22242 event naming this relay,
         * on [socket] only if it is still the current one. A relay in private mode (such as a
         * LocaPeer relay with PRIVATE_RELAY_ENABLED) refuses REQ and EVENT until this succeeds.
         */
        private suspend fun authenticate(socket: WebSocket, challenge: String) {
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val event = NostrEvent.buildSigned(
                privKeyHex = privHex,
                pubKeyHex = pubHex,
                kind = NostrEventKind.CLIENT_AUTH,
                content = "",
                tags = listOf(listOf("relay", url), listOf("challenge", challenge)),
                crypto = crypto
            )
            val frame = buildJsonArray {
                add(JsonPrimitive("AUTH"))
                add(json.encodeToJsonElement(event))
            }.toString()
            synchronized(connectLock) {
                if (removed || webSocket !== socket) return
                pendingAuthId = event.id
            }
            socket.send(frame)
        }

        /** The relay answered our AUTH: once accepted, re-send what it refused before. */
        private fun onAuthAnswer(accepted: Boolean, message: String) {
            pendingAuthId = null
            if (!accepted) {
                Log.w(TAG, "Relay $logHost refused authentication: ${message.take(200)}")
                return
            }
            Log.i(TAG, "Authenticated to $logHost")
            // REQs sent before the AUTH completed were answered with CLOSED "auth-required:".
            replaySubscriptions()
            resetOutboxRetry()
            // It may have ignored what it was sent before this.
            acks.resetRetries()
            flushPendingTo(this)
        }
        @Volatile var webSocket: WebSocket? = null
        @Volatile var isConnected = false
        /** Set once this relay is dropped from the live set; its late socket callbacks and
         *  pending backoff must then never resurrect a connection nobody tracks any more. */
        @Volatile private var removed = false
        // Serialises the connected/connecting check-then-act in [connect]; without it two
        // threads (a publish on IO plus the network callback) could both see no socket
        // and open duplicate WebSockets, leaking one.
        private val connectLock = Any()
        // Touched from OkHttp callback threads, sendEvent callers and the reconnect
        // coroutine; guarded by reconnectLock so concurrent scheduleReconnect calls
        // can't both pass the isActive check and arm duplicate backoff timers.
        private val reconnectLock = Any()
        private var reconnectJob: Job? = null
        private var reconnectAttempts = 0
        /** When [reconnectJob] is to connect (elapsedRealtime). */
        private var reconnectDueAtMs = 0L
        /** Monotonic time (System.nanoTime) the current socket opened, or null while closed. */
        private var openedAtNanos: Long? = null
        /** The socket a keep-alive probe went out on and has had no frame back since, or
         *  null. Any inbound frame proves liveness, not only the probe's own answer. */
        @Volatile private var unansweredProbeSocket: WebSocket? = null
        /** What the socket had received at the last keep-alive tick. Only the tick uses it. */
        private var receivedAtLastTick = 0L
        /** What the socket had received when its last complete message was handed over. */
        @Volatile private var receivedAtLastMessage = 0L
        /** Whether the last connection closed in the middle of a large message. */
        @Volatile private var closedMidMessage = false
        /** Until when the last probe may still be waiting to leave this phone (uptimeMillis, which
         *  stops with the ticks while the CPU sleeps). */
        private var probeSendingUntilMs = 0L
        /** When the last probe was sent (elapsedRealtime). */
        @Volatile private var probeSentAtMs = 0L

        /** A socket dropped for not answering a keep-alive probe, whose failure is a timeout. */
        @Volatile private var silentSocket: WebSocket? = null

        /** Records why this relay is not connected, keeping the time of a retry already set. */
        fun reportProblem(problem: RelayProblem) {
            if (removed) return
            val actual = if (canAttemptConnection()) problem else RelayProblem(RelayDownReason.OFFLINE)
            _relayProblems.update { it + (url to actual.copy(retryAtMs = it[url]?.retryAtMs)) }
        }

        /** Sets when the next attempt is due, or null once it starts or is parked. */
        private fun setRetryTime(atMs: Long?) = _relayProblems.update { problems ->
            problems[url]?.let { problems + (url to it.copy(retryAtMs = atMs)) } ?: problems
        }

        private fun receivedOn(socket: WebSocket?): Long = socket?.request()?.tag(ReceivedBytes::class)?.total ?: 0L

        /** Whether part of a large message is here and the rest is still to come. */
        fun isReceivingLargeMessage(): Boolean =
            receivedOn(webSocket) - receivedAtLastMessage >= LARGE_MESSAGE_BYTES

        /** One keep-alive step for this relay; see [keepAliveAction]. */
        fun keepAliveTick() {
            if (removed) return
            val socket = synchronized(connectLock) { webSocket.takeIf { isConnected } }
            val received = receivedOn(socket)
            val nowMs = android.os.SystemClock.uptimeMillis()
            val action = keepAliveAction(
                connected = socket != null,
                probeUnanswered = socket != null && unansweredProbeSocket === socket,
                receivedSinceLastTick = received - receivedAtLastTick,
                stillSending = nowMs < probeSendingUntilMs,
            )
            receivedAtLastTick = received
            when (action) {
                KeepAliveAction.NONE -> unansweredProbeSocket = null
                KeepAliveAction.WAIT -> Log.d(TAG, "Still sending to or receiving from $logHost")
                KeepAliveAction.RECYCLE -> {
                    Log.w(TAG, "No answer from $logHost since the last keep-alive probe; reconnecting")
                    unansweredProbeSocket = null
                    silentSocket = socket
                    // Runs the normal failure path (onFailure): outbox requeue and reconnect.
                    socket?.cancel()
                }
                KeepAliveAction.PROBE -> {
                    unansweredProbeSocket = socket
                    probeSendingUntilMs = nowMs + acks.sendTimeMs()
                    // A refused send means the socket is already closing; its own callback
                    // handles that, so there is nothing to wait for.
                    // Locked against sendTracked: an event stamped earlier must also go out earlier.
                    val sent = synchronized(connectLock) {
                        probeSentAtMs = android.os.SystemClock.elapsedRealtime()
                        socket?.send(KEEPALIVE_PROBE_FRAME)
                    }
                    if (sent != true) unansweredProbeSocket = null
                }
            }
        }

        private fun probeAnswered() {
            acks.answered(probeSentAtMs)
            removeExpiredAcks()
            // The connection works, so nothing else would send a row whose answer never came
            // until the next message or reconnect.
            if (acks.takeUnansweredRows(android.os.SystemClock.elapsedRealtime())) flushPendingTo(this)
        }

        fun connect() {
            synchronized(connectLock) {
                if (removed || isConnected || (webSocket != null)) return
                _relayStatus.update { it + (url to false) }
                setRetryTime(null)
                try {
                    Log.d(TAG, "Connecting to $logHost")
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", "LocaPeer/${com.locapeer.BuildConfig.VERSION_NAME} (https://github.com/daygle/LocaPeer)")
                        .tag(ReceivedBytes::class, ReceivedBytes())
                        .build()
                    webSocket = sockets().newWebSocket(request, Listener())
                    return
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect to $logHost: ${e.javaClass.simpleName}")
                    isConnected = false
                    webSocket = null
                    reportProblem(relayFailure(e, null))
                }
            }
            scheduleReconnect()
        }

        fun disconnect(keepOutbox: Boolean) {
            removed = true
            synchronized(reconnectLock) {
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempts = 0
            }
            val socket = synchronized(connectLock) {
                webSocket.also {
                    webSocket = null
                    isConnected = false
                }
            }
            // Its close callback will see a superseded socket. Keep retryable sends when
            // the relay was only evicted by the live cap.
            if (keepOutbox) requeueUnacknowledged()
            socket?.close(1000, "Disconnecting")
        }

        /** Clears connection state if [socket] is still the current one. Callbacks from a
         *  superseded socket must not clobber the state of its replacement. */
        private fun markClosed(socket: WebSocket): Boolean = synchronized(connectLock) {
            if (webSocket !== socket) return false
            forgetSocket()
            true
        }

        /** The caller holds [connectLock]. */
        private fun forgetSocket() {
            // Not for an attempt that never opened: it says nothing about the connection before it.
            if (isConnected) closedMidMessage = isReceivingLargeMessage()
            isConnected = false
            webSocket = null
        }

        /** Connect if idle. Leaves a pending backoff alone: publishing to a relay that is
         *  down must not turn every heartbeat and message into a fresh TCP+TLS attempt
         *  that bypasses the backoff (the queued event is flushed when it reconnects). */
        fun ensureConnecting() {
            if (webSocket != null || !canAttemptConnection()) return
            if (synchronized(reconnectLock) { reconnectJob?.isActive == true }) return
            connect()
        }

        /** Drop the current socket (if any) and reconnect at once. Used when the default
         *  network changes, which leaves the old socket bound to a network that is gone. */
        fun recycle() {
            if (removed) return
            val socket = synchronized(connectLock) { webSocket.also { forgetSocket() } }
            if (socket != null) {
                // Its own failure callback is ignored (no longer the current socket), so do
                // the close bookkeeping here: unacknowledged live sends go to the outbox.
                requeueUnacknowledged()
                _relayStatus.update { it + (url to false) }
                socket.cancel()
            }
            reconnectNow()
        }

        /** Cancel any pending backoff and attempt a connection right now. Safe to call when
         *  already connected/connecting - [connect] early-returns in that case. Used when
         *  the OS reports the network is back, so we don't sit out the backoff delay. */
        fun reconnectNow() {
            if (isConnected || webSocket != null) return
            synchronized(reconnectLock) {
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempts = 0
            }
            connect()
        }

        /** Connects if the pending backoff has passed while its timer stood still (see [onDeviceAwake]). */
        fun reconnectIfOverdue() {
            if (isConnected || webSocket != null || !canAttemptConnection()) return
            synchronized(reconnectLock) {
                if (reconnectJob?.isActive != true || android.os.SystemClock.elapsedRealtime() < reconnectDueAtMs) return
                reconnectJob?.cancel()
                reconnectJob = null
                // It still counts, so a relay that is down is not tried at every location fix.
                reconnectAttempts++
            }
            connect()
        }

        fun send(msg: String): Boolean =
            if (isConnected) webSocket?.send(msg) ?: false else false

        /** Sends [wire], the gift wrap [wireId], tracking it until the relay answers. Tracked
         *  before sending so a fast OK can't arrive before the entry exists. [frame] is the
         *  unwrapped event [innerId] as the outbox keeps it; [pendingRowId] is the outbox row
         *  being flushed, or null for a live send. */
        fun sendTracked(wireId: String, wire: String, frame: String, innerId: String, pendingRowId: Long?): Boolean =
            synchronized(connectLock) {
                val socket = webSocket
                if (removed || !isConnected || socket == null) return@synchronized false
                removeExpiredAcks()
                // Monotonic clock, like the history timers above: a wall-clock correction must not
                // change how old an unanswered send looks (see removeExpiredAcks).
                acks.sent(wireId, frame, pendingRowId, android.os.SystemClock.elapsedRealtime(), innerId, wire.length)
                val ok = socket.send(wire)
                if (!ok) acks.acknowledged(wireId)
                ok
            }

        /** Settles timed-out live sends, as an OK would; see [OutboxAckTracker.expire].
         *  Durable entries are never settled here: their outbox row stays for retry. */
        private fun removeExpiredAcks() {
            // Same clock as the stamp in sendTracked. A wall clock set forward would expire
            // every in-flight send at once.
            val expired = acks.expire(android.os.SystemClock.elapsedRealtime())
                .filter { it.pendingRowId == null }
            if (expired.isNotEmpty()) scope.launch {
                expired.forEach { entry -> _okEvents.emit(entry.innerId) }
            }
        }

        /** The relay answered OK for [eventId]: settle its outbox row, or keep it for retry.
         *  Returns the app event's own id, or null if [eventId] was not being tracked. */
        fun onRelayAnswer(eventId: String, accepted: Boolean, message: String): String? {
            val entry = acks.acknowledged(eventId) ?: return null
            acks.answered(entry.sentAtMs)
            if (accepted || OutboxAckTracker.isFinalRejection(message)) {
                val refused = !accepted && !OutboxAckTracker.isDuplicate(message)
                if (entry.pendingRowId != null || refused) scope.launch {
                    // Before the check below: when several relays refuse at about the same time,
                    // the last one must no longer see the others' rows as still waiting.
                    entry.pendingRowId?.let { pendingMessageDao.deleteById(it) }
                    if (refused) reportRefused(entry.innerId, url)
                }
                if (accepted) synchronized(outboxRetryLock) { outboxRetryAttempts = 0 }
            } else {
                // Transient rejection (e.g. rate-limited): a live send goes to the outbox, a
                // flushed row stays there, and either is retried after a backoff.
                if (entry.pendingRowId == null) {
                    // Arm the retry once the row exists, so the retry's flush can find it.
                    scope.launch {
                        queuePending(url, entry.message)
                        scheduleOutboxRetry()
                    }
                } else {
                    scheduleOutboxRetry()
                }
            }
            return entry.innerId
        }

        /** The socket closed: live sends still awaiting an OK go to the outbox; flushed rows
         *  are still there and will be resent on the next connection. */
        private fun requeueUnacknowledged() {
            removeExpiredAcks()
            val live = acks.drainOnClose().filter { it.pendingRowId == null }
            if (live.isNotEmpty()) scope.launch {
                queueForRetry(url, live.map { it.message })
            }
        }

        fun scheduleReconnect() {
            if (removed) return
            synchronized(reconnectLock) {
                if (reconnectJob?.isActive == true) return
                // Reset the backoff only after a connection that actually held. A relay that
                // accepts the socket and drops it at once (auth required, overloaded) would
                // otherwise be retried every ~5 s forever, each attempt a fresh TLS handshake.
                openedAtNanos?.let { openedAt ->
                    if (System.nanoTime() - openedAt >= STABLE_CONNECTION_NANOS) reconnectAttempts = 0
                }
                openedAtNanos = null
                reconnectDueAtMs = Long.MAX_VALUE // Until the wait below is known.
                reconnectJob = scope.launch {
                    // Exponential backoff: 5s, 10s, 20s, 40s … capped at 5 minutes, ±20% jitter
                    val attempt = synchronized(reconnectLock) { reconnectAttempts }
                    val baseDelay = minOf(5_000L * (1L shl attempt.coerceAtMost(6)), 300_000L)
                    val jitter = ((baseDelay * 0.2) * ((Math.random() * 2.0) - 1.0)).toLong()
                    val waitMs = (baseDelay + jitter).coerceAtLeast(1_000L)
                    Log.d(TAG, "Reconnecting to $logHost in ${waitMs}ms (attempt ${attempt + 1})")
                    setRetryTime(System.currentTimeMillis() + waitMs)
                    synchronized(reconnectLock) {
                        reconnectDueAtMs = android.os.SystemClock.elapsedRealtime() + waitMs
                    }
                    delay(waitMs.milliseconds)
                    if (!isStarted) return@launch
                    // Offline: park the retry instead of failing it and arming the next one.
                    // The network callback reconnects (and resets the backoff) on return.
                    if (!canAttemptConnection()) {
                        synchronized(reconnectLock) { reconnectJob = null }
                        setRetryTime(null)
                        return@launch
                    }
                    // Don't overwrite if another connection attempt started in the meantime
                    if (isConnected || webSocket != null) return@launch
                    synchronized(reconnectLock) {
                        reconnectAttempts++
                        // A synchronous connect failure must be able to arm the next retry.
                        reconnectJob = null
                    }
                    connect()
                }
            }
        }

        private inner class Listener : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(subsLock) {
                    synchronized(connectLock) {
                        if (this@RelayConnection.webSocket !== webSocket) {
                            // Superseded or removed while the handshake was in flight.
                            webSocket.close(1000, "Superseded")
                            return
                        }
                        historyRequests.clear()
                        liveSynced.clear()
                        pendingAuthId = null
                        unansweredProbeSocket = null
                        receivedAtLastMessage = 0L
                        isConnected = true
                    }
                }
                Log.d(TAG, "Connected to $logHost")
                synchronized(reconnectLock) { openedAtNanos = System.nanoTime() }
                _relayStatus.update { it + (url to true) }
                _relayProblems.update { it - url }
                resetOutboxRetry()
                replaySubscriptions()
                flushPendingTo(this@RelayConnection)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (removed || this@RelayConnection.webSocket !== webSocket) return
                // Any frame proves the socket is alive, so clear an outstanding keep-alive
                // probe before anything below can drop the frame (backpressure, size).
                if (unansweredProbeSocket === webSocket) unansweredProbeSocket = null
                receivedAtLastMessage = receivedOn(webSocket)
                // While the inbound queue is full, skip everything except a relay's OK answers.
                // Skipped events are replayed by resubscribeAll() once the queue drains, but an
                // OK is never resent: dropping it left an accepted message showing as sending,
                // and its outbox row waiting out the ack timeout. OK frames are small and need
                // no queue space, and relays send compact JSON, so the prefix check is enough.
                // An AUTH challenge is let through too: it is never resent on this socket, and a
                // private relay refuses everything else until it is answered.
                if (inboundBackpressured && !text.startsWith(OK_FRAME_PREFIX) &&
                    !text.startsWith(AUTH_FRAME_PREFIX)) {
                    stopLiveProgress()
                    return
                }
                // Bound parser/signature work before building a JSON tree. Legitimate inline
                // media envelopes fit well below this limit.
                if (text.length > 2 * 1024 * 1024) return
                // A relay sends in order, so any other frame means every event before it was
                // handled; an EVENT counts once it is queued (below).
                if (!text.startsWith(EVENT_FRAME_PREFIX)) markLiveDelivered()
                try {
                    val arr = json.parseToJsonElement(text) as? JsonArray ?: return
                    if (arr.isEmpty()) return
                    val type = (arr[0] as? JsonPrimitive)?.content ?: return
                    when (type) {
                        "EVENT" -> {
                            if (arr.size < 3) return
                            val wireId = (arr[1] as? JsonPrimitive)?.content ?: return
                            val wrap = json.decodeFromJsonElement<NostrEvent>(arr[2])
                            if (wireId.startsWith(HISTORY_SUBSCRIPTION_PREFIX)) synchronized(subsLock) {
                                historyRequests.values.firstOrNull { it.wireId == wireId }?.let {
                                    if (it.received < LEGACY_CATCH_UP_LIMIT) it.received++
                                    it.lastActivityMs = android.os.SystemClock.elapsedRealtime()
                                }
                            }
                            // Fast path: skip a wrap already opened (a copy from another relay, a
                            // relay retransmit, a resubscribe replay), so steady-state duplicates
                            // cost neither a signature check nor a decryption.
                            if (synchronized(recentEventLock) {
                                    wrap.id !in retryInboundWraps && openedWraps.isKnown(WRAP_BUCKET, wrap.id)
                                }) {
                                // The id covers the date, so a matching one is as good as the
                                // signature that was checked when the wrap was first opened.
                                if (wireId.startsWith(HISTORY_SUBSCRIPTION_PREFIX) &&
                                    NostrEvent.idMatches(wrap, crypto)) noteHistoryDate(wireId, wrap)
                                return
                            }
                            // Verify the signature BEFORE recording the id. The event id is a hash
                            // of the content only - it does not cover the signature - so a forged
                            // event can echo a known id with a content it doesn't hold the key for.
                            // If such an event were cached, the genuine event later arriving from an
                            // honest relay would be dropped as a duplicate. Refusing to cache
                            // unverified ids closes that cross-relay suppression vector.
                            if (!NostrEvent.verify(wrap, crypto)) {
                                // event.id is untrusted and unbounded; truncate so a hostile relay
                                // can't turn dropped-event logging into log spam / large allocations.
                                Log.w(TAG, "Dropping event ${wrap.id.take(16)} from $logHost: invalid signature")
                                return
                            }
                            noteHistoryDate(wireId, wrap)
                            // Loaded before any subscription is made; without it nothing can be read.
                            val (privHex, pubHex) = keyManager.loadedKeypair() ?: return
                            if (wrap.kind != NostrEventKind.GIFT_WRAP &&
                                wrap.kind != NostrEventKind.EPHEMERAL_GIFT_WRAP) {
                                // Only the old-release probe asks for anything else. Its events
                                // are not opened or processed: they only show who still needs to
                                // update.
                                if (wireId == LEGACY_PROBE_SUBSCRIPTION_ID &&
                                    wrap.tags.any { it.size >= 2 && it[0] == "p" && it[1].equals(pubHex, ignoreCase = true) } &&
                                    !_legacySightings.tryEmit(LegacySighting(wrap.pubkey, wrap.createdAt))) {
                                    // Not recorded or counted as delivered, so a resubscribe or
                                    // another relay's copy can report it again.
                                    stopLiveProgress()
                                    return
                                }
                                synchronized(recentEventLock) { openedWraps.record(WRAP_BUCKET, wrap.id) }
                                markLiveDelivered()
                                return
                            }
                            // Everything LocaPeer sends is gift-wrapped; anything else is not ours.
                            val event = GiftWrap.unwrap(wrap, privHex, pubHex, crypto)
                            if (event == null) {
                                Log.w(TAG, "Dropping event ${wrap.id.take(16)} from $logHost: not a gift wrap for us")
                                synchronized(recentEventLock) { openedWraps.record(WRAP_BUCKET, wrap.id) }
                                return
                            }
                            if (synchronized(recentEventLock) {
                                    isKnownInboundLocked(event).also {
                                        if (it) openedWraps.record(WRAP_BUCKET, wrap.id)
                                    }
                                }) return
                            // Enqueue and mark seen atomically: if the bounded queue is full, do
                            // not cache the id, so the relay can replay this event after reconnect.
                            val queuedBytes = incomingEventBytes(event)
                            // An event larger than the entire budget cannot be replayed into an
                            // empty queue; reject it instead of entering permanent backpressure.
                            if (queuedBytes > INBOUND_EVENT_QUEUE_MAX_BYTES) {
                                Log.w(TAG, "Dropping oversized queued event ${event.id.take(16)} from $logHost")
                                synchronized(recentEventLock) { openedWraps.record(WRAP_BUCKET, wrap.id) }
                                return
                            }
                            val enqueueState = synchronized(recentEventLock) {
                                when {
                                    isKnownInboundLocked(event) -> {
                                        openedWraps.record(WRAP_BUCKET, wrap.id)
                                        0
                                    }
                                    inboundQueuedBytes.get() + queuedBytes <= INBOUND_EVENT_QUEUE_MAX_BYTES &&
                                        inboundEvents.trySend(InboundFrame.Event(event, queuedBytes, wrap.createdAt, wrap.id)).isSuccess -> {
                                        inboundQueuedBytes.addAndGet(queuedBytes)
                                        inboundQueuedCount.incrementAndGet()
                                        dedupCache.record(event.pubkey, event.id)
                                        openedWraps.record(WRAP_BUCKET, wrap.id)
                                        retryInboundEvents.remove(event.pubkey to event.id)
                                        retryInboundWraps.remove(wrap.id)
                                        1
                                    }
                                    else -> {
                                        // Set under the lock the drainer re-checks under, so the
                                        // drainer cannot empty the queue before seeing the flag.
                                        inboundBackpressured = true
                                        2
                                    }
                                }
                            }
                            if (enqueueState != 2) markLiveDelivered()
                            if (enqueueState == 2) {
                                stopLiveProgress()
                                // Stop reading everywhere, then drop this socket so its active
                                // subscriptions replay the event once there is room again.
                                Log.w(TAG, "Inbound event queue full for $logHost; reconnecting to replay events")
                                webSocket.close(1013, "Inbound event queue full")
                            }
                        }
                        "EOSE" -> {
                            val subId = (arr.getOrNull(1) as? JsonPrimitive)?.content ?: return
                            if (subId == KEEPALIVE_SUBSCRIPTION_ID) {
                                probeAnswered()
                                // The probe has done its job; don't leave it open on the relay.
                                webSocket.send(KEEPALIVE_CLOSE_FRAME)
                                return
                            }
                            liveSubscriptionSynced(subId)
                            // Cursor metadata is an object. NIP-67 hint arrays use this slot too.
                            val pageData = arr.getOrNull(2) as? JsonObject
                            val page = pageData?.let {
                                try {
                                    json.decodeFromJsonElement<HistoryPage>(it)
                                } catch (_: IllegalArgumentException) {
                                    null
                                }
                            }
                            // A malformed extension can still mean more history is available.
                            endOfPage(webSocket, subId, page, unreadablePage = pageData != null && page == null)
                        }
                        "AUTH" -> {
                            val challenge = (arr.getOrNull(1) as? JsonPrimitive)
                                ?.takeIf { it.isString }?.content ?: return
                            if (challenge.isEmpty() || challenge.length > MAX_AUTH_CHALLENGE_CHARS) return
                            authAnswerer.onChallenge(webSocket, challenge)
                        }
                        "CLOSED" -> {
                            // NIP-01: the relay ended (or refused) a subscription and will send no
                            // EOSE for it. "auth-required:" is answered by the AUTH flow, which
                            // replays every subscription once it succeeds.
                            val subId = (arr.getOrNull(1) as? JsonPrimitive)
                                ?.takeIf { it.isString }?.content ?: return
                            // A refused keep-alive probe (e.g. auth-required before AUTH) is
                            // still an answer, and needs no log line every interval.
                            if (subId == KEEPALIVE_SUBSCRIPTION_ID) {
                                probeAnswered()
                                return
                            }
                            val message = (arr.getOrNull(2) as? JsonPrimitive)
                                ?.takeIf { it.isString }?.content.orEmpty()
                            Log.w(TAG, "CLOSED from $logHost: ${subId.take(64)} - ${message.take(200)}")
                            if (!message.startsWith("auth-required:") &&
                                subId.startsWith(HISTORY_SUBSCRIPTION_PREFIX)) {
                                historyRefused(webSocket, subId)
                            }
                        }
                        "NOTICE" -> {
                            val notice = (arr.getOrNull(1) as? JsonPrimitive)?.takeIf { it.isString }?.content
                            if (notice != null) Log.d(TAG, "NOTICE from $logHost: ${notice.take(200)}")
                        }
                        "OK" -> {
                            val eventId = (arr.getOrNull(1) as? JsonPrimitive)
                                ?.takeIf { it.isString }?.content ?: return
                            val accepted = (arr.getOrNull(2) as? JsonPrimitive)
                                ?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull() ?: return
                            val message = (arr.getOrNull(3) as? JsonPrimitive)
                                ?.takeIf { it.isString }?.content.orEmpty()
                            if (eventId == pendingAuthId) {
                                onAuthAnswer(accepted, message)
                                return
                            }
                            val innerId = onRelayAnswer(eventId, accepted, message) ?: return
                            // "duplicate" means the relay already has it, so it was sent.
                            if (accepted || OutboxAckTracker.isDuplicate(message)) {
                                // Listeners know the app event's id, not the wrap's.
                                scope.launch { _okEvents.emit(innerId) }
                                Log.i(TAG, "OK from $logHost: accepted ${eventId.take(64)}")
                            } else {
                                // Both strings are relay-supplied and unbounded.
                                Log.w(TAG, "OK from $logHost: rejected ${eventId.take(64)} - ${message.take(200)}")
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse message from $logHost: ${e.javaClass.simpleName}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                
                when {
                    code == 403 -> {
                        Log.e(TAG, "Relay $logHost rejected connection (403 Forbidden). Check User-Agent or authentication.")
                    }
                    t is javax.net.ssl.SSLHandshakeException || t is SSLPeerUnverifiedException -> {
                        val h = response?.handshake
                        val handshakeInfo = if (h != null) {
                            "Cipher: ${h.cipherSuite}, Protocol: ${h.tlsVersion}, Peer: ${h.peerPrincipal}"
                        } else {
                            "No handshake data"
                        }
                        Log.e(TAG, "Relay $logHost TLS failure: ${t.javaClass.simpleName}. $handshakeInfo")
                        Log.e(TAG, "Possible causes: Missing intermediate certs on server, or untrusted CA.")
                    }
                    code == 502 || t.message?.contains("502") == true -> {
                        Log.d(TAG, "Relay $logHost is temporarily offline (502 Bad Gateway)")
                    }
                    code == 503 || t.message?.contains("503") == true -> {
                        Log.d(TAG, "Relay $logHost is currently busy (503 Service Unavailable)")
                    }
                    code == 504 || t.message?.contains("504") == true -> {
                        Log.d(TAG, "Relay $logHost timed out (504 Gateway Timeout)")
                    }
                    t is java.net.SocketTimeoutException -> {
                        Log.d(TAG, "Relay $logHost connection attempt timed out")
                    }
                    else -> {
                        Log.w(TAG, "Relay $logHost connection issue: ${t.javaClass.simpleName}${if (code != null) " (Code: $code)" else ""}")
                    }
                }
                if (!markClosed(webSocket)) return
                requeueUnacknowledged()
                reportProblem(
                    if (silentSocket === webSocket) RelayProblem(RelayDownReason.TIMED_OUT) else relayFailure(t, code)
                )
                silentSocket = null
                _relayStatus.update { it + (url to false) }
                scheduleReconnect()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Reply to the peer's close frame so OkHttp releases the socket and calls onClosed.
                // Answer with a normal close rather than echoing [code]: OkHttp rejects the
                // reserved codes a relay can report here (e.g. 1005 "no status") with an
                // IllegalArgumentException, which turned a clean close into a failure.
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "Closed $logHost: $code")
                if (!markClosed(webSocket)) return
                requeueUnacknowledged()
                reportProblem(relayClosed(reason))
                _relayStatus.update { it + (url to false) }
                scheduleReconnect() // A relay-initiated normal close is not a request to stay offline.
            }
        }
    }
}

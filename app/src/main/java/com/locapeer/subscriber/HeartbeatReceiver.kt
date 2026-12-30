package com.locapeer.subscriber

import com.locapeer.util.backgroundScope
import android.content.Context
import android.util.Log
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrFilter
import com.locapeer.nostr.GIFT_WRAP_MAX_BACKDATE_S
import com.locapeer.nostr.HistoryPage
import com.locapeer.nostr.LEGACY_CATCH_UP_LIMIT
import com.locapeer.nostr.RelayUpdate
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "HeartbeatReceiver"
private const val SUB_ID = "lp-hb"
private const val SUB_ID_CATCHUP = "lp-catchup"
// Live requests are ephemeral and may never be replayed by a relay. Keep retries short enough
// that the viewer's session is still current and later events are not held up indefinitely.
private const val LIVE_RETRY_ATTEMPTS = 4
private const val LIVE_RETRY_INITIAL_DELAY_MS = 1_000L
private const val LIVE_RETRY_TIMEOUT_MS = 12_000L
// How long a failed event may hold the sync points back. One that fails every time, or that the
// relays no longer have, would otherwise hold them, and have the history replayed, for good.
private const val FAILED_EVENT_HOLD_MS = 5 * 60_000L

/** Retry in the ordered collector, without depending on relay storage or starting another handler. */
internal suspend fun retryLiveViewRequest(
    event: NostrEvent,
    handle: suspend (NostrEvent) -> Unit,
    timeoutMs: Long = LIVE_RETRY_TIMEOUT_MS,
    initialDelayMs: Long = LIVE_RETRY_INITIAL_DELAY_MS,
    attempts: Int = LIVE_RETRY_ATTEMPTS,
): Boolean = withTimeoutOrNull(timeoutMs) {
    repeat(attempts) { attempt ->
        try {
            handle(event)
            return@withTimeoutOrNull true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle live-view request ${event.id} (attempt ${attempt + 1})", e)
        }
        if (attempt + 1 < attempts) delay(initialDelayMs shl attempt)
    }
    false
} ?: false
// The old-release probe's catch-up: enough to find each contact still on an old release among a
// day of their small events, without downloading every heartbeat they sent.
private const val LEGACY_PROBE_LIMIT = 200
// Message catch-up starts this far before the saved sync point. It absorbs sender clock
// skew and events a relay had replayed but this device had not yet processed when the
// sync point was saved; redelivered messages are dropped by their event id.
private const val MSG_CATCHUP_OVERLAP_S = 300L
/** The same for the control and location sync points. */
private const val CATCHUP_OVERLAP_S = 5L
// Throttle for persisting the message sync point while events are flowing.
private const val MSG_EPOCH_SAVE_INTERVAL_S = 300L
// Heartbeats are far more numerous than control events, so cap their replay window tighter.
// Heartbeats expire on relays after the same span (see HEARTBEAT_RELAY_TTL_S): a longer catch-up
// would only ask for events the relay may already have dropped.
private const val MAX_HB_CATCHUP_SECONDS = com.locapeer.beacon.HEARTBEAT_RELAY_TTL_S

/**
 * Messages and their receipts/purges. Replayed from the saved message sync point at start, so
 * anything a contact sent while this app was not running is still delivered.
 */
private val MESSAGE_KINDS = listOf(
    NostrEventKind.ENCRYPTED_DM,
    NostrEventKind.DELIVERY_ACK,
    NostrEventKind.READ_RECEIPT,
    NostrEventKind.MESSAGE_REACTION,
    NostrEventKind.MESSAGE_EDIT,
    NostrEventKind.MESSAGE_REPLY,
    NostrEventKind.PURGE_REQUEST,
    NostrEventKind.MESSAGE_PURGE_REQUEST
)

/**
 * Where the message catch-up starts: [MSG_CATCHUP_OVERLAP_S] before the saved sync point,
 * never further back than [MAX_CATCHUP_SECONDS]. With no sync point yet (first run, or a
 * restored backup) it starts from now rather than pulling in a month of old conversations.
 */
internal fun messageCatchUpSince(lastSyncEpoch: Long, nowEpoch: Long): Long =
    if (lastSyncEpoch <= 0L) nowEpoch
    else maxOf(lastSyncEpoch - MSG_CATCHUP_OVERLAP_S, nowEpoch - MAX_CATCHUP_SECONDS).coerceAtMost(nowEpoch)

/**
 * The oldest event, by its own time, that this session accepts in each group of kinds: the
 * `since` each group's subscription used before relays saw only gift wraps. Live-only kinds (a
 * live-view request) carry the sender's own clock, which can run behind ours, so they reach as far
 * back as the real-time subscription does; [LiveViewEvents] tells a new request from an old one.
 */
internal data class ReceiveFloors(val control: Long, val messages: Long, val heartbeats: Long, val liveOnly: Long)

/** The floors for a session starting at [nowEpoch], from the three saved sync points. */
internal fun receiveFloorsAt(nowEpoch: Long, lastControl: Long, lastMessage: Long, lastHeartbeat: Long) =
    ReceiveFloors(
        control = catchUpSince(lastControl, nowEpoch, MAX_CATCHUP_SECONDS),
        messages = messageCatchUpSince(lastMessage, nowEpoch),
        heartbeats = catchUpSince(lastHeartbeat, nowEpoch, MAX_HB_CATCHUP_SECONDS),
        liveOnly = nowEpoch - GIFT_WRAP_MAX_BACKDATE_S
    )

/**
 * Just before the saved sync point, at most [window] back. A sync point saved while the clock ran
 * ahead counts as now: taken as it is, it would drop every new event until the clock caught up.
 */
private fun catchUpSince(lastSyncEpoch: Long, nowEpoch: Long, window: Long): Long =
    maxOf(minOf(lastSyncEpoch, nowEpoch) - CATCHUP_OVERLAP_S, nowEpoch - window)

/**
 * Whether an event from before [floor] only reached a relay after it: the sender was offline when they
 * wrote it, say. Such an event is new here however old it is. Its wrap is dated after the event, while
 * one sent at once is dated before, and at most [GIFT_WRAP_MAX_BACKDATE_S] before it was sent.
 */
internal fun arrivedLate(createdAt: Long, wrappedAt: Long, floor: Long): Boolean =
    createdAt < floor && wrappedAt > createdAt && wrappedAt >= floor - GIFT_WRAP_MAX_BACKDATE_S

/** The floor for [kind]; 0 before the subscriptions are made, when nothing can arrive anyway. */
internal fun ReceiveFloors?.floorFor(kind: Int): Long = when {
    this == null -> 0L
    kind == NostrEventKind.HEARTBEAT || kind == NostrEventKind.SOS_ALERT -> heartbeats
    kind in MESSAGE_KINDS -> messages
    kind in CONTROL_KINDS -> control
    else -> liveOnly
}

private val CONTROL_KINDS = listOf(
    NostrEventKind.TRACK_REQUEST,
    NostrEventKind.TRACK_ACCEPT,
    NostrEventKind.TRACK_DECLINE,
    NostrEventKind.PEER_REMOVED,
    NostrEventKind.DELETE_MY_MESSAGES,
    NostrEventKind.DELETE_MY_LOCATION,
    NostrEventKind.SUPERVISED_UNLOCK_REQUEST,
    NostrEventKind.SUPERVISED_UNLOCK_RESPONSE,
    NostrEventKind.SUPERVISED_REGISTER,
    NostrEventKind.SUPERVISED_REGISTER_ACCEPT,
    NostrEventKind.SUPERVISED_REGISTER_DECLINE,
    NostrEventKind.SUPERVISED_INVITE,
    NostrEventKind.SUPERVISED_INVITE_RESPONSE,
    NostrEventKind.SUPERVISED_SUPERVISOR_END,
    NostrEventKind.SUPERVISED_DISABLE_REQUEST,
    NostrEventKind.SUPERVISED_DISABLE_RESPONSE,
    NostrEventKind.SUPERVISED_WIPE_NOTICE,
    NostrEventKind.CONTACT_ADD_REQUEST,
    NostrEventKind.CONTACT_ADD_RESPONSE,
    NostrEventKind.SETTINGS_CHANGE_SUMMARY,
    NostrEventKind.TRACKING_ALERT,
    NostrEventKind.CIRCLE_LEAVE,
    NostrEventKind.CIRCLE_DISBAND,
    NostrEventKind.SHARING_PAUSED,
    NostrEventKind.ARRIVAL,
    NostrEventKind.SOS_ENDED,
    NostrEventKind.EVENT_DELETION
)

/**
 * Subscribes to everything sent to this device and hands each event to the class for its kind, in
 * the order received. It also keeps the message sync point: how far back the next session asks.
 */
@Singleton
class HeartbeatReceiver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val relayClient: NostrRelayClient,
    private val keyManager: KeyManager,
    private val messageDao: MessageDao,
    private val circleReceiptDao: com.locapeer.data.dao.CircleReceiptDao,
    private val peerDao: PeerDao,
    private val prefs: AppPreferences,
    private val supervisionApprovalManager: SupervisionApprovalManager,
    private val outdatedContacts: com.locapeer.peer.OutdatedContacts,
    private val heartbeatStore: HeartbeatStore,
    private val locationEvents: LocationEvents,
    private val liveViewEvents: LiveViewEvents,
    private val messageEvents: MessageEvents,
    private val supervisionEvents: SupervisionEvents,
    private val circleEvents: CircleEvents,
    private val contactEvents: ContactEvents
) {
    private val scope = backgroundScope(TAG)
    private val json = Json { ignoreUnknownKeys = true }

    /** Oldest event of each kind this session accepts; see [ReceiveFloors]. */
    @Volatile private var receiveFloors: ReceiveFloors? = null

    /** Start of this session's control catch-up; saved as the next baseline once a relay has
     *  finished replaying it (0 = not subscribed yet, or already saved). */
    @Volatile private var pendingControlEpoch = 0L

    /** Message sync point last written to disk (throttled, see [advanceMessageBaseline]). */
    @Volatile private var lastPersistedMsgEpoch = 0L

    @Volatile private var messageCatchUpEpoch = 0L

    /** True once a connected relay has finished replaying the message catch-up, so "now" is a
     *  valid sync point. Cleared whenever no relay is connected: the next connection replays
     *  the gap first. */
    @Volatile private var messagesInSync = false

    /** An event that could not be handled and that the relay client was asked to replay. */
    private class FailedEvent(val event: NostrEvent, val wrapId: String, val sinceMs: Long)

    /** Failed events by id. Only the ordered collector in [start] uses this. */
    private val failedInboundEvents = LinkedHashMap<String, FailedEvent>()

    /** A catch-up was read to its end while [failedInboundEvents] still held the sync points back. */
    @Volatile private var catchUpHeldBack = false

    fun start() {
        com.locapeer.util.AppNotifications.ensureChannels(context)
        supervisionApprovalManager.pending.onEach { request ->
            try {
                supervisionEvents.updateApprovalNotification(request)
            } catch (e: SecurityException) {
                Log.w(TAG, "Approval notifications unavailable", e)
            }
        }.launchIn(scope)
        // Relay OK -> a sent 1:1 message moves SENDING -> SENT (never regressing a delivered or
        // read one; see MessageDao.markSentByNostrEventId). Collected here, always on, rather than
        // only while a chat screen is alive: a message sent offline is usually flushed from the
        // outbox in the background, and its OK (a non-replayed flow) would otherwise be dropped,
        // leaving the message on "sending" for good.
        relayClient.okEvents
            .onEach { eventId ->
                try {
                    messageDao.markSentByNostrEventId(eventId)
                    circleReceiptDao.markSent(eventId)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to mark message sent", e)
                }
            }
            .launchIn(scope)
        relayClient.refusedEvents
            .onEach { eventId ->
                try {
                    messageDao.markFailedByNostrEventId(eventId)
                    circleReceiptDao.markFailed(eventId)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to mark message as not sent", e)
                }
            }
            .launchIn(scope)
        scope.launch {
            // Everything a running app is sending is newer, or waits in the outbox.
            val startedAt = System.currentTimeMillis() -
                (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
            try {
                messageDao.markLostFailed(startedAt)
                circleReceiptDao.markLostFailed(startedAt)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Failed to mark the messages that were never sent", e)
            }
        }
        // Channel names are user-visible: rebuild them when the app language changes.
        com.locapeer.util.AppLocale.changes.drop(1)
            .onEach { com.locapeer.util.AppNotifications.ensureChannels(context) }
            .launchIn(scope)
        relayClient.relayStatus
            .onEach { status ->
                if (status.values.none { it }) {
                    messagesInSync = false
                    catchUpHeldBack = false
                    heartbeatStore.catchUpNeeded()
                }
            }
            .launchIn(scope)
        val receivingUpdates = kotlinx.coroutines.CompletableDeferred<Unit>()
        scope.launch {
            receivingUpdates.await()
            val (_, pubHex) = keyManager.ensureKeypair()
            relayClient.connect()
            val nowEpoch = Instant.now().epochSecond

            // Relays only see gift wraps (kind 1059, or 21059 for ephemeral signals), so every
            // subscription asks for those addressed to us and the kind inside is sorted out after
            // opening. A wrap is dated up to GIFT_WRAP_MAX_BACKDATE_S in the past, so each
            // subscription reaches back that much further than the events it is meant to find.
            val lastControlEpoch = prefs.getLastControlSubEpoch()
            val lastMsgEpoch = prefs.getLastMessageSubEpoch()
            val lastHbEpoch = prefs.getLastHeartbeatSubEpoch()
            val floors = receiveFloorsAt(nowEpoch, lastControlEpoch, lastMsgEpoch, lastHbEpoch)
            pendingControlEpoch = nowEpoch
            // Never ahead of the clock, or the sync points could not move until it caught up.
            lastPersistedMsgEpoch = minOf(lastMsgEpoch, nowEpoch)
            messageCatchUpEpoch = nowEpoch
            heartbeatStore.catchUpStarted(
                at = nowEpoch, savedEpoch = maxOf(minOf(lastHbEpoch, nowEpoch), floors.heartbeats)
            )
            receiveFloors = floors

            // Real-time subscription: every event from this moment forward.
            relayClient.subscribe(
                SUB_ID,
                NostrFilter(
                    kinds = listOf(NostrEventKind.GIFT_WRAP, NostrEventKind.EPHEMERAL_GIFT_WRAP),
                    pTags = listOf(pubHex),
                    since = nowEpoch - GIFT_WRAP_MAX_BACKDATE_S
                )
            )

            // Catch-up: everything sent while this app was not running, from the oldest of the
            // three sync points. Control events (PEER_REMOVED, TRACK_DECLINE, deletions) and
            // messages are capped at MAX_CATCHUP_SECONDS, location at MAX_HB_CATCHUP_SECONDS;
            // relays can no longer tell the kinds apart, so [receiveFloors] applies each limit
            // once the wrap is open, exactly where the relay used to.
            val catchUpSince =
                minOf(floors.control, floors.messages, floors.heartbeats) - GIFT_WRAP_MAX_BACKDATE_S
            relayClient.subscribe(
                SUB_ID_CATCHUP,
                NostrFilter(
                    kinds = listOf(NostrEventKind.GIFT_WRAP),
                    pTags = listOf(pubHex),
                    since = catchUpSince,
                    limit = LEGACY_CATCH_UP_LIMIT,
                    historyPage = HistoryPage()
                )
            )
            // Contacts still on a release from before gift wrapping publish their old kinds
            // unwrapped. Nothing from them can be read any more, but seeing one says they need to
            // update (see OutdatedContacts).
            relayClient.subscribe(
                com.locapeer.nostr.LEGACY_PROBE_SUBSCRIPTION_ID,
                NostrFilter(
                    kinds = com.locapeer.peer.LEGACY_PROBE_KINDS,
                    pTags = listOf(pubHex),
                    since = nowEpoch - com.locapeer.peer.LEGACY_PROBE_LOOKBACK_S,
                    limit = LEGACY_PROBE_LIMIT
                )
            )
            Log.d(
                TAG,
                "Catch-up since epoch $catchUpSince (control $lastControlEpoch, messages $lastMsgEpoch, " +
                    "location $lastHbEpoch)"
            )
        }

        relayClient.legacySightings
            .onEach { sighting ->
                try {
                    // Only a contact's own key counts, so strangers can't fill the list.
                    if (peerDao.getPeer(sighting.pubkey) != null) {
                        outdatedContacts.sawLegacy(sighting.pubkey, sighting.createdAt)
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "Unable to record an old-release contact", e)
                }
            }
            .launchIn(scope)

        relayClient.updates
            .onSubscription { receivingUpdates.complete(Unit) }
            .onEach { update ->
              giveUpOnOldFailures()
              if (update is RelayUpdate.CatchUpComplete) {
                  try {
                      completeCatchUp(update.subscriptionId)
                  } catch (e: Exception) {
                      if (e is kotlinx.coroutines.CancellationException) throw e
                      Log.w(TAG, "Unable to save catch-up checkpoint", e)
                  }
                  return@onEach
              }
              val (event, wrappedAt, wrapId) = update as RelayUpdate.Event
              // Any gift-wrapped event shows the sender runs a current release, and says which
              // protocol it speaks. Only a contact's declaration is kept.
              outdatedContacts.sawModern(event.pubkey, event.createdAt)
              val protocol = com.locapeer.nostr.protocolOf(event)
              if (outdatedContacts.wantsProtocol(event.pubkey, event.createdAt, protocol)) {
                  try {
                      if (peerDao.getPeer(event.pubkey) != null) {
                          outdatedContacts.sawProtocol(event.pubkey, event.createdAt, protocol)
                      }
                  } catch (e: Exception) {
                      if (e is kotlinx.coroutines.CancellationException) throw e
                      Log.w(TAG, "Unable to record a contact's protocol", e)
                  }
              }
              // Older than its kind's catch-up window: the relay would once have filtered it out.
              val floor = receiveFloors.floorFor(event.kind)
              val late = arrivedLate(event.createdAt, wrappedAt, floor)
              if (event.createdAt < floor && !late) return@onEach
              // A single malformed/hostile event must never cancel the collector and stop
              // all future event processing - isolate every dispatch.
              var handled = false
              try {
                when (event.kind) {
                    NostrEventKind.HEARTBEAT, NostrEventKind.SOS_ALERT -> locationEvents.processEvent(event)
                    NostrEventKind.PURGE_REQUEST -> locationEvents.processPurgeRequest(event)
                    NostrEventKind.MESSAGE_PURGE_REQUEST -> messageEvents.processMsgPurgeRequest(event)
                    NostrEventKind.ENCRYPTED_DM -> messageEvents.processDmInBackground(event)
                    NostrEventKind.READ_RECEIPT -> messageEvents.processReadReceiptInBackground(event)
                    NostrEventKind.DELIVERY_ACK -> messageEvents.processDeliveryAckInBackground(event)
                    NostrEventKind.MESSAGE_REACTION -> messageEvents.processReaction(event)
                    NostrEventKind.MESSAGE_EDIT -> messageEvents.processMessageEdit(event)
                    NostrEventKind.MESSAGE_REPLY -> messageEvents.processMessageReply(event)
                    NostrEventKind.SUPERVISED_UNLOCK_REQUEST -> supervisionEvents.processUnlockRequest(event)
                    NostrEventKind.SUPERVISED_UNLOCK_RESPONSE -> supervisionEvents.processUnlockResponse(event)
                    NostrEventKind.SUPERVISED_REGISTER -> supervisionEvents.processRegisterRequest(event)
                    NostrEventKind.SUPERVISED_REGISTER_ACCEPT -> supervisionEvents.processRegisterResponse(event, accepted = true)
                    NostrEventKind.SUPERVISED_REGISTER_DECLINE -> supervisionEvents.processRegisterResponse(event, accepted = false)
                    NostrEventKind.SUPERVISED_INVITE -> supervisionEvents.processSupervisedInvite(event)
                    NostrEventKind.SUPERVISED_INVITE_RESPONSE -> supervisionEvents.processSupervisedInviteResponse(event)
                    NostrEventKind.SUPERVISED_SUPERVISOR_END -> supervisionEvents.processSupervisedSupervisorEnd(event)
                    NostrEventKind.SUPERVISED_DISABLE_REQUEST -> supervisionEvents.processSupervisedDisableRequest(event)
                    NostrEventKind.SUPERVISED_DISABLE_RESPONSE -> supervisionEvents.processSupervisedDisableResponse(event)
                    NostrEventKind.SUPERVISED_WIPE_NOTICE -> supervisionEvents.processSupervisedWipeNotice(event)
                    NostrEventKind.CONTACT_ADD_REQUEST -> supervisionEvents.processContactAddRequest(event)
                    NostrEventKind.CONTACT_ADD_RESPONSE -> supervisionEvents.processContactAddResponse(event)
                    NostrEventKind.SETTINGS_CHANGE_SUMMARY -> supervisionEvents.processSettingsChangeSummary(event)
                    NostrEventKind.TRACK_REQUEST -> contactEvents.processTrackRequest(event)
                    // Handled in order (not launched) so an accept and a later removal or
                    // decline from the same contact can't apply out of order.
                    NostrEventKind.TRACK_ACCEPT -> contactEvents.processTrackAccept(event)
                    NostrEventKind.TRACK_DECLINE -> contactEvents.processTrackDecline(event)
                    NostrEventKind.PEER_REMOVED -> contactEvents.processPeerRemoved(event)
                    NostrEventKind.DELETE_MY_MESSAGES -> contactEvents.processDeleteMyMessages(event)
                    NostrEventKind.DELETE_MY_LOCATION -> contactEvents.processDeleteMyLocation(event)
                    NostrEventKind.TRACKING_ALERT -> locationEvents.processTrackingAlert(event)
                    NostrEventKind.CIRCLE_LEAVE -> circleEvents.processCircleLeave(event)
                    NostrEventKind.CIRCLE_DISBAND -> circleEvents.processCircleDisband(event)
                    // Live-only wraps may not be stored by relays. Retry here, in order, and
                    // stop once the bounded window expires rather than blocking catch-up.
                    NostrEventKind.LIVE_VIEW_REQUEST -> {
                        if (!retryLiveViewRequest(event, liveViewEvents::processLiveViewRequest)) {
                            Log.w(TAG, "Dropping live-view request ${event.id} after local retries")
                            return@onEach
                        }
                    }
                    NostrEventKind.SHARING_PAUSED -> locationEvents.processSharingPaused(event)
                    NostrEventKind.ARRIVAL -> locationEvents.processArrival(event)
                    NostrEventKind.SOS_ENDED -> locationEvents.processSosEnded(event)
                    NostrEventKind.EVENT_DELETION -> messageEvents.processDeletionEvent(event)
                }
                handled = true
                val _ = failedInboundEvents.remove(event.id)
                if (failedInboundEvents.isEmpty()) relayClient.inboundRecovered()
                relayClient.rememberProcessed(event, saveNow = late)
                releaseHeldCatchUp()
                if (event.kind in MESSAGE_KINDS) advanceMessageBaseline(event.createdAt)
              } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (handled) {
                    // The event was applied. Do not replay it just because bookkeeping failed.
                    Log.w(TAG, "Failed to record handled event ${event.id} (kind ${event.kind})", e)
                } else {
                    Log.w(TAG, "Failed to handle event ${event.id} (kind ${event.kind}); it stays retryable", e)
                    val _ = failedInboundEvents.getOrPut(event.id) {
                        FailedEvent(event, wrapId, android.os.SystemClock.elapsedRealtime())
                    }
                    // The location baseline has its own live-event updates. Freeze it too until
                    // catch-up has replayed every failed event and reports completion again.
                    heartbeatStore.catchUpNeeded()
                    relayClient.retryInbound(event, wrapId)
                }
              }
            }
            .launchIn(scope)
    }

    private suspend fun completeCatchUp(subscriptionId: String) {
        // Completion arrives in the same ordered stream as the events. The older
        // pages must be processed before a checkpoint can move past this replay.
        // One catch-up covers all three sync points, so finishing it advances each of them.
        if (subscriptionId != SUB_ID_CATCHUP) return
        // A failed event can still be unreplayed: keep every checkpoint before it until the
        // replay succeeds or is given up; see [releaseHeldCatchUp].
        if (failedInboundEvents.isNotEmpty()) {
            catchUpHeldBack = true
            return
        }
        catchUpHeldBack = false
        if (pendingControlEpoch > 0L) {
            prefs.setLastControlSubEpoch(pendingControlEpoch)
            pendingControlEpoch = 0L
        }
        messagesInSync = true
        advanceMessageBaseline(messageCatchUpEpoch)
        heartbeatStore.catchUpFinished()
    }

    /** The last failed event was handled or given up: a catch-up that ended meanwhile counts now. */
    private suspend fun releaseHeldCatchUp() {
        if (catchUpHeldBack && failedInboundEvents.isEmpty()) completeCatchUp(SUB_ID_CATCHUP)
    }

    /** Stops retrying events that have failed for [FAILED_EVENT_HOLD_MS]. */
    private suspend fun giveUpOnOldFailures() {
        if (failedInboundEvents.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val old = failedInboundEvents.values.filter { now - it.sinceMs >= FAILED_EVENT_HOLD_MS }
        if (old.isEmpty()) return
        old.forEach {
            Log.w(TAG, "Giving up on event ${it.event.id} (kind ${it.event.kind})")
            relayClient.abandonInbound(it.event, it.wrapId)
            val _ = failedInboundEvents.remove(it.event.id)
        }
        try {
            releaseHeldCatchUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to save catch-up checkpoint", e)
        }
    }

    /**
     * Persist the message sync point (throttled) after the replay is complete.
     * Use the session start or a processed message's time, since live messages
     * can still be queued while the final catch-up frame is being applied.
     */
    private suspend fun advanceMessageBaseline(epoch: Long) {
        if (!messagesInSync || failedInboundEvents.isNotEmpty()) return
        val safeEpoch = epoch.coerceAtMost(Instant.now().epochSecond)
        if (safeEpoch < lastPersistedMsgEpoch + MSG_EPOCH_SAVE_INTERVAL_S) return
        prefs.setLastMessageSubEpoch(safeEpoch)
        lastPersistedMsgEpoch = safeEpoch
    }
}

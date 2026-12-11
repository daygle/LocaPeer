package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.entity.PendingRequestEntity
import com.locapeer.invite.ContactAddExecutor
import com.locapeer.invite.InviteData
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.util.backgroundScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How long a queued add stays answerable. It must outlive the window in which
 * [com.locapeer.subscriber.HeartbeatReceiver] still accepts the supervisor's answer (300 s)
 * plus relay slack: pruning the intent before its answer arrives makes an approved add
 * vanish silently, while the supervisor's device shows the approval as done. The old 60 s
 * timeout did exactly that for any supervisor who took longer than a minute.
 */
internal const val CONTACT_ADD_TIMEOUT_MS = 360_000L

/**
 * How long an approved-but-never-executed add may be resumed after a process death. The
 * physical add normally takes milliseconds; this only covers a crash between the approval
 * and its execution, so a decision found hours later is not silently applied.
 *
 * An approved add whose reply is still owed is deliberately NOT bounded by this: see
 * [OWED_REPLY_WINDOW_MS].
 */
internal const val APPROVED_RECOVERY_WINDOW_MS = 10 * 60_000L

/**
 * How long an owed reply survives a restart. An owed reply means the accept already committed
 * (its receipt proves it) and only the TRACK_ACCEPT never went out, so resuming it cannot
 * apply a stale decision - it sends the answer the contact is still waiting for. The contact's
 * add is already done on this side, and the supervisor has been told the approval succeeded,
 * so a ten-minute recovery window dropped the reply for good after any longer outage. Bound by
 * the executor's receipt lifetime, which is the only evidence that a reply is still owed.
 */
internal const val OWED_REPLY_WINDOW_MS = 24 * 60 * 60_000L

internal fun contactAddTimeoutDelayMs(requestedAt: Long, nowMillis: Long): Long =
    (requestedAt + CONTACT_ADD_TIMEOUT_MS - nowMillis).coerceAtLeast(0L)

/**
 * Per-action approval queue for adding NEW tracking destinations while supervised
 * (kinds 1067/1068). Both doors a supervised device has for establishing new shares
 * flow through here:
 *
 *  - [com.locapeer.invite.ScanViewModel.confirmAdd] (outbound: scanning someone's invite),
 *  - [com.locapeer.invite.PendingRequestActions.accept] (inbound: accepting their track
 *    request after they scanned this device's invite).
 *
 * The queue supports SEVERAL simultaneous decisions (they run independently), and the
 * intents are persisted in DataStore so a decision that lands right after a process kill
 * can still complete: the supervisor's answer window is what bounds the wait, not the
 * lifetime of a screen. Each queued entry times out after [CONTACT_ADD_TIMEOUT_MS], which
 * is deliberately longer than the answer window the receiver accepts.
 *
 * An approval is written to disk BEFORE the physical add runs, and any intent still marked
 * approved at startup is resumed: a process death between "the supervisor approved" and
 * "the contact exists" finishes the add instead of losing it. Resuming is safe because
 * both executor operations are idempotent for the database - the peer row is upserted by
 * its key, and an inbound accept is a compare-and-delete transaction on the reviewed
 * request - so a crash cannot produce a second contact.
 */
@Singleton
class ContactAddApprovalManager @Inject constructor(
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences,
    private val executor: ContactAddExecutor
) {
    /** What to DO when the supervisor approves. Serialized with the queue for durability. */
    @kotlinx.serialization.Serializable
    data class StoredAccept(
        val senderPubkey: String,
        val locationRole: String,
        val messagingEnabled: Boolean,
        // Null for older queued entries: these cannot safely authorize a particular request.
        val request: PendingRequestEntity? = null
    )

    @kotlinx.serialization.Serializable
    data class StoredContactAddIntent(
        val requestId: String,
        val contactPubkeyHex: String,
        val contactName: String,
        /** Outbound scan/invite: the full staged invite. */
        val scan: InviteData? = null,
        /** Inbound track-request accept: the review screen's chosen role/messaging. */
        val accept: StoredAccept? = null,
        val requestedAt: Long = 0,
        /** Set (and persisted) when the supervisor approves, before the physical add runs, so
         *  a process death mid-add can finish this exact decision on the next start. */
        val approvedAt: Long? = null,
        /** Set once this add's result has been reported, for the intent kept only to retry a
         *  reply that never went out. A later caller must not wait on such an intent. */
        val reportedAt: Long? = null
    )

    enum class AddResult { COMPLETED, DENIED, FAILED }

    sealed interface AddAction {
        data class OutboundScan(val invite: InviteData) : AddAction
        data class InboundAccept(
            val request: PendingRequestEntity,
            val locationRole: String,
            val messagingEnabled: Boolean
        ) : AddAction
    }

    data class PendingAdd(
        val requestId: String,
        val contactPubkeyHex: String,
        val contactName: String,
        val requestedAt: Long
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = backgroundScope("ContactAddApproval")
    private val mutex = Mutex()
    /** Serialises execution of approved intents: a live answer, the start-time recovery and
     *  a reconnect retry must not publish the same reply twice. */
    private val deliveryMutex = Mutex()

    /** The live queue; mirrored to DataStore on every mutation. */
    private val queue = mutableListOf<StoredContactAddIntent>()
    private val _pending = MutableStateFlow<List<PendingAdd>>(emptyList())
    val pending: StateFlow<List<PendingAdd>> = _pending.asStateFlow()

    /** UI-facing decision callbacks, keyed by requestId. In-memory by design: they only
     *  update screen state; the durable effect (the add itself) lives in the intent. */
    private val callbacks = HashMap<String, (AddResult) -> Unit>()
    /** Callers that repeated a request while its approved add was already running; they get the
     *  running add's result, keyed by the request id they attached to. */
    private val extraCallbacks = HashMap<String, MutableList<(AddResult) -> Unit>>()
    private val claimed = HashSet<String>()

    private val timeouts = HashMap<String, Job>()

    // All queue operations await restoration; otherwise a new write or a response can win
    // the mutex before the saved queue has been read and silently discard pending decisions.
    private val initialization = scope.async {
        val resume = mutex.withLock {
            val loaded = loadPersistedLocked()
            // A pending intent waits for a supervisor answer; an approved one already has
            // its answer and is about to be executed. Claim it first so a duplicate late
            // answer cannot run the same add alongside the recovery.
            loaded.filter { it.approvedAt == null }.forEach { intent ->
                armTimeout(intent.requestId, timeoutDelayMs(intent.requestedAt))
            }
            loaded.filter { it.approvedAt != null }.onEach { claimed.add(it.requestId) }
        }
        publish()
        // Outside the lock: the physical add can touch the network.
        resume.forEach { completeApproved(it) }
    }

    init {
        // A kept intent means the contact exists and only its TRACK_ACCEPT is unsent. Retry
        // whenever a relay becomes reachable, not just at the next start: the user should not
        // have to restart the app to deliver the answer. StateFlow replays its current status,
        // so a relay that is already connected at construction is covered too.
        scope.launch {
            relayClient.relayStatus
                .map { status -> status.values.any { connected -> connected } }
                .distinctUntilChanged()
                .filter { connected -> connected }
                .collect { retryOwedReplies() }
        }
    }

    /**
     * Queue a contact-add decision for the supervisor, invoking [onDecided]
     * with the completed, denied/timed-out, or failed outcome.
     * A new request for the SAME contact supersedes the previous one.
     */
    suspend fun requestAdd(
        contactPubkeyHex: String,
        contactName: String,
        action: AddAction,
        onDecided: (AddResult) -> Unit
    ) {
        initialization.await()
        val settings = prefs.settings.first()
        val supervisorPubkey = settings.supervisorPubkey
        if (!settings.supervisionActive || supervisorPubkey.isEmpty()) {
            // The caller already delegated the action to us. If supervision ended between
            // checks, perform it here before reporting success rather than losing the add.
            val completed = when (action) {
                is AddAction.OutboundScan -> executor.performOutboundAdd(action.invite)
                is AddAction.InboundAccept -> executor.completeInboundAccept(
                    action.request, action.locationRole, action.messagingEnabled
                )
            }
            onDecided(if (completed) AddResult.COMPLETED else AddResult.FAILED)
            return
        }

        val requestId = UUID.randomUUID().toString()
        val intent = StoredContactAddIntent(
            requestId = requestId,
            contactPubkeyHex = contactPubkeyHex,
            contactName = contactName.take(64),
            scan = (action as? AddAction.OutboundScan)?.invite,
            accept = (action as? AddAction.InboundAccept)?.let {
                StoredAccept(it.request.senderPubkey, it.locationRole, it.messagingEnabled, it.request)
            },
            requestedAt = System.currentTimeMillis()
        )

        var supersededCallbacks = emptyList<(AddResult) -> Unit>()
        var attachedToRunning = false
        var resolvedUnqueued: AddResult? = null
        mutex.withLock {
            val running = queue.firstOrNull {
                it.requestId in claimed && it.contactPubkeyHex.equals(contactPubkeyHex, ignoreCase = true)
            }
            if (running != null) {
                resolvedUnqueued = when {
                    // Scanning an invite and accepting an inbound request are different work. The
                    // running add must not report this one as done: the accept would never run,
                    // its request would stay unread and no TRACK_ACCEPT would be sent.
                    !sameAction(running, intent) -> AddResult.FAILED
                    // This add already finished and only its reply is being retried. Nothing runs
                    // again, and a callback attached to it would never fire.
                    running.reportedAt != null -> AddResult.COMPLETED
                    // Still executing: attach, so this caller gets the real outcome instead of
                    // FAILED beside a contact that is about to appear.
                    else -> null
                }
                if (resolvedUnqueued == null) {
                    extraCallbacks.getOrPut(running.requestId) { mutableListOf() }.add(onDecided)
                    attachedToRunning = true
                }
                return@withLock
            }
            // Same contact => supersede (the supervisor answers the newest request only;
            // a stale duplicate would double-fire the physical add).
            val superseded = queue.filter {
                it.contactPubkeyHex.equals(contactPubkeyHex, ignoreCase = true)
            }
            superseded.forEach { timeouts.remove(it.requestId)?.cancel() }
            supersededCallbacks = superseded.mapNotNull { callbacks.remove(it.requestId) }
            queue.removeAll {
                it.contactPubkeyHex.equals(contactPubkeyHex, ignoreCase = true) ||
                    it.requestId == requestId
            }
            callbacks[requestId] = onDecided
            queue.add(intent)
            persistLocked()
            armTimeout(requestId, timeoutDelayMs(intent.requestedAt))
        }
        if (attachedToRunning) return
        val resolved = resolvedUnqueued
        if (resolved != null) {
            onDecided(resolved)
            return
        }
        supersededCallbacks.forEach { callback -> runCatching { callback(AddResult.DENIED) } }
        publish()

        try {
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val payload = json.encodeToString(
                ContactAddRequestPayload(
                    requestId = requestId,
                    contactPubkeyHex = contactPubkeyHex,
                    contactName = intent.contactName
                )
            )
            val encrypted = crypto.nip44Encrypt(crypto.hexToBytes(privHex), supervisorPubkey, payload)
            relayClient.publishEvent(
                NostrEvent.build(
                    privKeyHex = privHex,
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.CONTACT_ADD_REQUEST,
                    content = encrypted,
                    tags = listOf(listOf("p", supervisorPubkey)),
                    crypto = crypto
                )
            )
        } catch (e: CancellationException) {
            // Cancelled mid-publish: the request may well have gone out, so leave the
            // intent for its answer window instead of reporting a denial nobody made.
            throw e
        } catch (e: Exception) {
            // No path to the supervisor: treat as a denial so nothing treats silence as
            // consent; the queued intent is dropped with it.
            android.util.Log.w(TAG, "Failed to send contact-add request", e)
            removeFromQueue(requestId, decided = AddResult.DENIED)
        }
    }

    /** The supervisor's kind-1068 answer (delivered by HeartbeatReceiver). */
    fun handleResponse(requestId: String, approved: Boolean) {
        scope.launch {
            initialization.await()
            if (!approved) {
                removeFromQueue(requestId, decided = AddResult.DENIED)
                return@launch
            }
            val intent = mutex.withLock {
                val index = queue.indexOfFirst { it.requestId == requestId }
                if (index < 0 || !claimed.add(requestId)) null else {
                    timeouts.remove(requestId)?.cancel()
                    // Persist the decision BEFORE the physical add: if the process dies here,
                    // startup recovery finishes this intent instead of losing the approval.
                    val approved = queue[index].copy(approvedAt = System.currentTimeMillis())
                    queue[index] = approved
                    persistLocked()
                    approved
                }
            } ?: return@launch
            // Kept persisted until execution completes; duplicate responses and timeouts
            // cannot claim it while the physical add is running.
            completeApproved(intent)
        }
    }

    /**
     * Run an approved intent once and drop it. Called for a live answer and for a resumed
     * approval after a crash; [claimed] makes the two mutually exclusive inside a process,
     * and the executor's compare-and-delete/upsert semantics make a repeat across processes
     * harmless (it cannot create the contact twice).
     */
    private suspend fun completeApproved(intent: StoredContactAddIntent) {
        deliveryMutex.withLock { finishApproved(intent) }
    }

    private suspend fun finishApproved(intent: StoredContactAddIntent) {
        val completed = try {
            executeLocked(intent)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Approved contact add failed to complete", e)
            false
        }
        // An inbound accept writes its receipt in the same transaction as the add, so a receipt
        // still present after a failed execution means the contact EXISTS and only the
        // TRACK_ACCEPT is unsent. Keep the intent (it holds the reply data) so the next recovery
        // - at start or on the next reconnect - resends just the reply, and report the add
        // itself as done.
        val replyOwed = !completed && owesReplyOnly(intent)
        if (replyOwed) markReported(intent.requestId)
        removeFromQueue(
            intent.requestId,
            decided = if (completed || replyOwed) AddResult.COMPLETED else AddResult.FAILED,
            finishClaimed = true,
            keepIntent = replyOwed,
        )
    }

    /**
     * Records that this intent's result has been reported. The intent stays queued while its
     * reply is retried, so a later caller for the same contact sees a finished add, not one
     * still running. Persisted, so the state survives a restart.
     */
    private suspend fun markReported(requestId: String) {
        mutex.withLock {
            val index = queue.indexOfFirst { it.requestId == requestId }
            if (index < 0 || queue[index].reportedAt != null) return@withLock
            queue[index] = queue[index].copy(reportedAt = System.currentTimeMillis())
            persistLocked()
        }
    }

    /**
     * True when [second] asks for the same work as [first]. A caller may share an outcome only
     * with an identical action: a scan and an inbound accept for one contact are different adds.
     */
    private fun sameAction(first: StoredContactAddIntent, second: StoredContactAddIntent): Boolean {
        val firstScan = first.scan
        val secondScan = second.scan
        if (firstScan != null || secondScan != null) {
            return firstScan != null && secondScan != null &&
                firstScan.publicKeyHex.equals(secondScan.publicKeyHex, ignoreCase = true)
        }
        val firstAccept = first.accept
        val secondAccept = second.accept
        val firstRequest = firstAccept?.request
        val secondRequest = secondAccept?.request
        if (firstAccept == null || secondAccept == null || firstRequest == null || secondRequest == null) {
            return false
        }
        return firstAccept.senderPubkey.equals(secondAccept.senderPubkey, ignoreCase = true) &&
            firstRequest.senderPubkey.equals(secondRequest.senderPubkey, ignoreCase = true) &&
            firstRequest.receivedAt == secondRequest.receivedAt &&
            firstAccept.locationRole == secondAccept.locationRole &&
            firstAccept.messagingEnabled == secondAccept.messagingEnabled
    }

    /**
     * Resend what an approved add still owes after a relay reconnect: the add committed, the
     * receipt survived, and only the TRACK_ACCEPT is missing. Claimed intents are the ones
     * kept for exactly this reason, and [deliveryMutex] keeps the pass away from an answer
     * that is already being executed.
     */
    private suspend fun retryOwedReplies() {
        try {
            // Before the lock: initialization resumes approved intents while holding it.
            initialization.await()
            deliveryMutex.withLock {
                val owed = mutex.withLock {
                    queue.filter {
                        it.approvedAt != null && it.requestId in claimed && it.accept?.request != null
                    }
                }
                owed.forEach { intent ->
                    val completed = try {
                        executeLocked(intent)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "Failed to resend an owed contact-add reply", e)
                        false
                    }
                    if (completed) {
                        // No callback is left on a kept intent: it already reported COMPLETED.
                        removeFromQueue(intent.requestId, decided = null, finishClaimed = true)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to retry owed contact-add replies", e)
        }
    }

    /** The physical add, from a stored intent (executor owns both paths). */
    private suspend fun executeLocked(intent: StoredContactAddIntent): Boolean =
        when {
            intent.scan != null -> executor.performOutboundAdd(intent.scan, intent.requestId)
            intent.accept?.request != null && intent.accept.senderPubkey == intent.accept.request.senderPubkey ->
                executor.completeInboundAccept(
                    intent.accept.request,
                    intent.accept.locationRole,
                    intent.accept.messagingEnabled,
                    // Ties the accept to this durable intent so a crash before the reply is
                    // finished by recovery instead of losing the answer.
                    receiptId = intent.requestId
                )
            else -> false
        }

    /** Withdraw a pending decision for [contactPubkeyHex] (screen cancelled/reset). */
    suspend fun cancelPending(contactPubkeyHex: String) {
        initialization.await()
        removeFromQueueFor(contactPubkeyHex)
    }

    private suspend fun removeFromQueue(
        requestId: String,
        decided: AddResult?,
        fromTimeout: Boolean = false,
        finishClaimed: Boolean = false,
        keepIntent: Boolean = false
    ): StoredContactAddIntent? {
        var removed: StoredContactAddIntent? = null
        var timeout: Job? = null
        var callback: ((AddResult) -> Unit)? = null
        var extras = emptyList<(AddResult) -> Unit>()
        mutex.withLock {
            if (requestId in claimed && !finishClaimed) return@withLock
            // A kept intent stays claimed, so a duplicate answer cannot run it again in this
            // process; the next start re-claims it from persistence for the retry.
            if (finishClaimed && !keepIntent) claimed.remove(requestId)
            removed = queue.firstOrNull { it.requestId == requestId }
            if (removed == null) return@withLock
            timeout = timeouts.remove(requestId)
            callback = callbacks.remove(requestId)
            extras = extraCallbacks.remove(requestId).orEmpty()
            if (!keepIntent) {
                queue.removeAll { it.requestId == requestId }
                persistLocked()
            }
        }
        if (removed != null) {
            if (!fromTimeout) timeout?.cancel()
            callback?.let { onDecided ->
                decided?.let { result -> runCatching { onDecided(result) } }
            }
            if (decided != null) extras.forEach { extra -> runCatching { extra(decided) } }
            publish()
        }
        return removed
    }

    private suspend fun removeFromQueueFor(contactPubkeyHex: String) {
        var removedCallbacks = emptyList<(AddResult) -> Unit>()
        mutex.withLock {
            val removed = queue.filter { it.requestId !in claimed && it.contactPubkeyHex.equals(contactPubkeyHex, ignoreCase = true) }
            removed.forEach { timeouts.remove(it.requestId)?.cancel() }
            removedCallbacks = removed.mapNotNull { callbacks.remove(it.requestId) }
            queue.removeAll(removed.toSet())
            persistLocked()
        }
        removedCallbacks.forEach { callback -> runCatching { callback(AddResult.DENIED) } }
        publish()
    }


    private fun armTimeout(requestId: String, delayMs: Long = CONTACT_ADD_TIMEOUT_MS) {
        timeouts[requestId]?.cancel()
        timeouts[requestId] = scope.launch {
            delay(delayMs)
            removeFromQueue(requestId, decided = AddResult.DENIED, fromTimeout = true)
        }
    }

    private fun timeoutDelayMs(requestedAt: Long): Long =
        contactAddTimeoutDelayMs(requestedAt, System.currentTimeMillis())

    /** Load persisted intents at construction; drop anything older than the supervisor's
     *  decision freshness window (they can no longer be answered, only re-requested). */
    private suspend fun loadPersistedLocked(): List<StoredContactAddIntent> {
        val raw = prefs.getContactAddIntentsJson() ?: return emptyList()
        val stored = runCatching {
            json.decodeFromString<List<StoredContactAddIntent>>(raw)
        }.getOrDefault(emptyList())
        val now = System.currentTimeMillis()
        val answerCutoff = now - CONTACT_ADD_TIMEOUT_MS
        queue.clear()
        queue.addAll(
            stored.filter { intent ->
                // An approved intent is a decision already made: keep it even though its
                // request is past the answer window, so a crash mid-add can be finished
                // instead of silently dropping the approval. How long depends on whether
                // the add already ran: an owed reply is retried for as long as its receipt
                // lives (sending it applies nothing), while an un-executed approval keeps
                // the short window because applying it late would add a contact nobody is
                // waiting for.
                val approvedAt = intent.approvedAt
                if (approvedAt != null) {
                    val window = if (owesReplyOnly(intent)) OWED_REPLY_WINDOW_MS
                                 else APPROVED_RECOVERY_WINDOW_MS
                    now - approvedAt <= window
                } else intent.requestedAt >= answerCutoff
            }
        )
        if (queue.size != stored.size) persistLocked()
        return queue.toList()
    }

    /** The accept committed (its receipt survived) and only the TRACK_ACCEPT is still unsent. */
    private suspend fun owesReplyOnly(intent: StoredContactAddIntent): Boolean {
        if (intent.accept?.request == null) return false
        return try {
            executor.hasReceipt(intent.requestId)
        } catch (e: CancellationException) {
            // Not a "no": an unanswered read is not proof the reply went out, and swallowing
            // the cancellation here would prune an intent the caller still owes.
            throw e
        } catch (e: Exception) {
            // A receipt read that fails is not proof the reply was sent; fall back to the
            // shorter recovery window rather than claiming the reply is owed.
            false
        }
    }

    private suspend fun persistLocked() {
        prefs.setContactAddIntentsJson(
            if (queue.isEmpty()) null else json.encodeToString(queue.toList())
        )
    }

    /** All queue mutations happen under [mutex]; snapshot under the same lock so the
     *  plain list copy can't race a concurrent edit. */
    private suspend fun publish() {
        mutex.withLock {
            _pending.value = queue.map { intent ->
                PendingAdd(
                    requestId = intent.requestId,
                    contactPubkeyHex = intent.contactPubkeyHex,
                    contactName = intent.contactName,
                    requestedAt = intent.requestedAt
                )
            }
        }
    }

    private companion object {
        const val TAG = "ContactAddApproval"
    }
}

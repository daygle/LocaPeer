package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.nostr.DurableRelayQueue
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.nostr.onRelayReachable
import com.locapeer.nostr.unexpired
import com.locapeer.settings.AppPreferences
import com.locapeer.util.backgroundScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Supervisor side of supervised-mode approvals: what the supervised device is asking for
 * (unlock its settings session, release supervised mode entirely, or add a new tracking
 * destination) and the answer the supervisor gives it.
 *
 * A decision is written to disk BEFORE it is published. An answer that fails to publish -
 * a build/encrypt error, a process death between the click and the send - therefore survives
 * and is replayed whenever a relay becomes reachable, including at the next start. With no
 * relay connected the publish itself still succeeds: the relay client keeps the event in its
 * persistent outbox, and no relay acknowledgement is awaited here. Without that record the supervisor's click was silently lost while the
 * supervised device sat waiting for an answer that would never come.
 */
@Singleton
class SupervisionApprovalManager @Inject constructor(
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val endedSender: SupervisionEndedSender,
) {
    /** What the supervised device is asking for: unlock its settings session, release
     *  supervised mode entirely, or add a new tracking destination. Same approval surface,
     *  different response kind. */
    @Serializable
    enum class RequestType { UNLOCK, DISABLE, CONTACT_ADD }

    @Serializable
    data class PendingRequest(
        val fromPubkey: String,
        val deviceName: String,
        val requestId: String,
        val type: RequestType = RequestType.UNLOCK
    )

    /** A decision recorded before publishing, so an outage or a crash cannot lose it. */
    @Serializable
    data class StoredAnswer(
        val request: PendingRequest,
        val approved: Boolean,
        val recordedAt: Long = 0
    )

    private val _pending = MutableStateFlow<PendingRequest?>(null)
    val pending: StateFlow<PendingRequest?> = _pending.asStateFlow()
    private val pendingLock = Any()
    private data class Entry(val request: PendingRequest, val deadline: Long, val wallDeadline: Long)
    private val queue = ArrayDeque<Entry>()
    private val admissions = ArrayDeque<Pair<String, Long>>()
    /** Requests already answered in this process, oldest first. The supervised device resends
     *  an unanswered request with the same id when a relay reconnects, and the original may
     *  also still arrive from an outbox; neither may open a second dialog for an answered one. */
    private val answeredKeys = LinkedHashSet<String>()

    private val scope = backgroundScope("SupervisionApproval")
    private val json = Json { ignoreUnknownKeys = true }
    // Published BEFORE the supervisor drops its own supervision flag (onPublished). If the publish
    // fails, both sides remain supervised - consistent, and the record is retried - whereas clearing
    // first would leave the device gated with nobody left to answer it.
    private val answers = DurableRelayQueue(
        tag = TAG,
        relayClient = relayClient,
        serializer = StoredAnswer.serializer(),
        read = prefs::getPendingSupervisionAnswersJson,
        write = prefs::setPendingSupervisionAnswersJson,
        // Older than the request windows they belong to.
        prune = { stored, now ->
            stored.unexpired(now, MAX_ANSWER_AGE_MS, MAX_STORED_ANSWERS, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) }
        },
        onPublished = { applyApprovedRelease(it.request, it.approved) },
        buildEvent = ::buildEvent,
    )

    init {
        val _ = scope.onRelayReachable(relayClient, TAG) { answers.retryAll() }
    }

    // Deadlines are bounded by the sender's original five-minute request window.
    fun setPending(request: PendingRequest, remainingMs: Long = 300_000L) {
        synchronized(pendingLock) {
            val now = System.nanoTime() / 1_000_000L
            prune(now)
            val key = answerKey(request)
            if (remainingMs <= 0 || key in answeredKeys || queue.any { answerKey(it.request) == key }) return
            // Bound both the outstanding work and the interruption rate across request types.
            // A retry of the same request never spends another slot.
            val sender = request.fromPubkey
            if (queue.size >= 64 || queue.count { it.request.fromPubkey == sender } >= 8 ||
                admissions.size >= 256 || admissions.count { it.first == sender } >= 6
            ) return
            val ttl = remainingMs.coerceAtMost(300_000L)
            val entry = Entry(request, now + ttl, System.currentTimeMillis() + ttl)
            queue.addLast(entry)
            admissions.addLast(sender to now)
            _pending.value = queue.first().request
            scope.launch {
                kotlinx.coroutines.delay(ttl)
                synchronized(pendingLock) { prune(System.nanoTime() / 1_000_000L) }
            }
        }
    }

    private fun prune(now: Long) {
        // nanoTime can pause in deep sleep. Check wall time too before accepting a tap.
        val wallNow = System.currentTimeMillis()
        queue.removeAll { it.deadline <= now || it.wallDeadline <= wallNow }
        while (admissions.isNotEmpty() && now - admissions.first().second >= 60_000L) {
            admissions.removeFirst()
        }
        _pending.value = queue.firstOrNull()?.request
    }

    /** Claim only the request shown by the dialog, ignoring stale or repeated clicks. */
    internal fun claimPending(request: PendingRequest): Boolean = synchronized(pendingLock) {
        prune(System.nanoTime() / 1_000_000L)
        if (_pending.value != request) return@synchronized false
        queue.removeFirst()
        _pending.value = queue.firstOrNull()?.request
        answeredKeys += answerKey(request)
        while (answeredKeys.size > MAX_ANSWERED_KEYS) answeredKeys.remove(answeredKeys.first())
        true
    }

    private fun answerKey(request: PendingRequest) =
        "${request.fromPubkey}:${request.type}:${request.requestId}"

    internal suspend fun applyApprovedRelease(request: PendingRequest, approved: Boolean) {
        if (approved && request.type == RequestType.DISABLE) {
            sharingConfigDao.clearSupervision(request.fromPubkey)
            // The device acts on the 1065 approval only while it still holds that exact request
            // (it times out after five minutes - SupervisedModeManager.ANSWER_TIMEOUT_MS - and is
            // gone after a restart). If it missed it, it
            // would stay gated while this side - now released - ignores its every request. The
            // durable "supervision ended" notice releases it regardless; a device that already
            // released itself has no supervisor recorded and ignores the notice.
            endedSender.send(request.fromPubkey, "")
        }
    }

    fun respond(request: PendingRequest, approved: Boolean) {
        if (!claimPending(request)) return
        scope.launch {
            val answer = StoredAnswer(request, approved, System.currentTimeMillis())
            try {
                // Record first: the answer must survive anything that happens before it is sent.
                val stored = try {
                    answers.update { pending ->
                        if (pending.any { answerKey(it.request) == answerKey(request) }) pending else pending + answer
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Failed to record supervision answer", e)
                    false
                }
                if (stored) answers.retryAll() else answers.sendUnstored(answer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Failed to deliver supervision answers", e)
            }
        }
    }

    private suspend fun buildEvent(answer: StoredAnswer): NostrEvent {
        val request = answer.request
        val (_, pubHex) = keyManager.ensureKeypair()
        val payload: String
        val kind: Int
        when (request.type) {
            RequestType.UNLOCK -> {
                payload = json.encodeToString(
                    UnlockResponsePayload(requestId = request.requestId, approved = answer.approved)
                )
                kind = NostrEventKind.SUPERVISED_UNLOCK_RESPONSE
            }
            RequestType.DISABLE -> {
                payload = json.encodeToString(
                    SupervisedDisableResponsePayload(requestId = request.requestId, approved = answer.approved)
                )
                kind = NostrEventKind.SUPERVISED_DISABLE_RESPONSE
            }
            RequestType.CONTACT_ADD -> {
                payload = json.encodeToString(
                    ContactAddResponsePayload(requestId = request.requestId, approved = answer.approved)
                )
                kind = NostrEventKind.CONTACT_ADD_RESPONSE
            }
        }
        return NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = kind,
            content = payload,
            tags = listOf(listOf("p", request.fromPubkey)),
            crypto = crypto
        )
    }

    private companion object {
        const val TAG = "SupervisionApproval"

        /** Answers older than this belong to requests the other side has given up on. */
        const val MAX_ANSWER_AGE_MS = 24 * 60 * 60_000L

        /** Answered requests remembered for duplicate suppression; far more than are live. */
        const val MAX_ANSWERED_KEYS = 256

        /** Backstop in case answers pile up across many crashes while offline. */
        const val MAX_STORED_ANSWERS = 64
    }
}

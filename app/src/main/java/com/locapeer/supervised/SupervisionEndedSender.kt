package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.nostr.DurableRelayQueue
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.nostr.onRelayReachable
import com.locapeer.settings.AppPreferences
import com.locapeer.util.backgroundScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "SupervisionEnded"

/**
 * Sends the supervisor's "I stopped supervising you" notice (kind 1063) with a durable record,
 * so a notice whose publish failed - or that was interrupted by a process death right after the
 * switch was flipped - is sent again on the next start or reconnect.
 *
 * The notice matters more than a courtesy message: it is the only in-band signal the other
 * device has to clear its supervised state. One that never arrives leaves that device sharing
 * its location behind an unlock gate it can no longer answer, and the local switch already says
 * the supervision is over. The record is therefore written BEFORE publishing and kept, without
 * expiring, until the notice has been handed to the relay client; from there the client's
 * persistent outbox keeps it until a relay takes it, however long the device is offline. No
 * relay acknowledgement is awaited here.
 */
@Singleton
class SupervisionEndedSender @Inject constructor(
    private val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
) {
    /** One unsent notice; the notice carries no state of its own beyond who it is for. */
    @Serializable
    data class PendingEndNotice(
        val peerPubkey: String,
        val peerRelay: String,
        /** When the notice was recorded; kept for ordering and diagnostics. */
        val recordedAt: Long = 0
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = backgroundScope("SupervisionEnded")
    private val queue = DurableRelayQueue(
        tag = TAG,
        relayClient = relayClient,
        serializer = PendingEndNotice.serializer(),
        read = prefs::getPendingSupervisionEndNoticesJson,
        write = prefs::setPendingSupervisionEndNoticesJson,
        relayUrl = { it.peerRelay },
        buildEvent = ::buildEvent,
    )

    init {
        val _ = scope.onRelayReachable(relayClient, TAG) { queue.retryAll() }
    }

    /** Record the notice, then try to send it. Safe to call from a UI action. */
    suspend fun send(peerPubkey: String, peerRelay: String) {
        val notice = PendingEndNotice(peerPubkey, peerRelay, System.currentTimeMillis())
        // Ending supervision twice for the same peer is still one notice; a queued one is
        // refreshed rather than duplicated.
        queue.update { pending -> (pending.filterNot { it.peerPubkey == peerPubkey } + notice).takeLast(MAX_PENDING) }
        val _ = queue.deliver(notice)
    }

    /**
     * Drop a not-yet-published notice for [peerPubkey] because supervision was turned back on.
     * Left in place, a retry pass could publish it AFTER the fresh 1061 invite, and an ended
     * notice delivered after the invite is accepted clears the supervision the two devices
     * just re-established. A notice already handed to the relay client cannot be recalled,
     * but the outbox keeps publish order, so it reaches the device before the new invite.
     */
    suspend fun cancel(peerPubkey: String) {
        queue.update { pending -> pending.filterNot { it.peerPubkey == peerPubkey } }
    }

    private suspend fun buildEvent(notice: PendingEndNotice): NostrEvent {
        val (_, pubHex) = keyManager.ensureKeypair()
        val payload = json.encodeToString(SupervisedSupervisorEndPayload(supervisorPubkeyHex = pubHex))
        return NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = NostrEventKind.SUPERVISED_SUPERVISOR_END,
            content = payload,
            tags = listOf(listOf("p", notice.peerPubkey)),
            crypto = crypto
        )
    }

    private companion object {
        /** One per peer in practice; this only bounds a pathological backlog. */
        const val MAX_PENDING = 32
    }
}

package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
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
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "SupervisionInvite"

/**
 * Sends the supervisor's "may I supervise you?" invite (kind 1061) with a durable record, so
 * an invite whose publish failed - or that was interrupted by a process death right after the
 * switch was flipped - is sent at the next start or reconnect instead of being lost.
 *
 * The switch is written locally before the invite goes out, so a lost invite leaves this
 * device showing a supervision the other side was never asked to consent to and never sees.
 * The record is written BEFORE publishing and cleared once the invite has been handed to the
 * relay client, whose persistent outbox keeps it until a relay takes it (no relay
 * acknowledgement is awaited here).
 *
 * Turning the switch back off drops a record that has not been published yet ([cancel]). It
 * cannot recall an invite already handed to the relay client; that one is followed by the
 * ended notice, which the outbox delivers after it, so the peer still ends up unsupervised.
 */
@Singleton
class SupervisionInviteSender @Inject constructor(
    private val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
) {
    /** An invite owed to a peer; one per peer, refreshed by a later invite. */
    @Serializable
    data class PendingInvite(
        val peerPubkey: String,
        val peerRelay: String,
        /** When the invite was recorded; 0 for a record written by an older build. */
        val recordedAt: Long = 0
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = backgroundScope("SupervisionInvite")
    private val queue = DurableRelayQueue(
        tag = TAG,
        relayClient = relayClient,
        serializer = PendingInvite.serializer(),
        read = prefs::getPendingSupervisionInvitesJson,
        write = prefs::setPendingSupervisionInvitesJson,
        // An invitation this old would ask the device to consent to a supervision the supervisor
        // has long forgotten about.
        prune = { invites, now ->
            invites.unexpired(now, MAX_INVITE_AGE_MS, MAX_PENDING, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) }
        },
        relayUrl = { it.peerRelay },
        buildEvent = ::buildEvent,
    )

    init {
        val _ = scope.onRelayReachable(relayClient, TAG) { queue.retryAll() }
    }

    /** Record the invite, then try to send it. */
    suspend fun send(peerPubkey: String, peerRelay: String) {
        val invite = PendingInvite(peerPubkey, peerRelay, System.currentTimeMillis())
        queue.update { pending -> pending.filterNot { it.peerPubkey == peerPubkey } + invite }
        val _ = queue.deliver(invite)
    }

    /** Drop a not-yet-published invite for [peerPubkey] (the user turned the switch back off). */
    suspend fun cancel(peerPubkey: String) {
        queue.update { pending -> pending.filterNot { it.peerPubkey == peerPubkey } }
    }

    private suspend fun buildEvent(invite: PendingInvite): NostrEvent {
        val (_, pubHex) = keyManager.ensureKeypair()
        val settings = prefs.settings.first()
        val myRelay = relayClient.advertisedRelay()
        val payload = json.encodeToString(
            SupervisedInvitePayload(
                supervisorName = settings.displayName.ifBlank { pubHex.take(8) },
                supervisorRelayUrl = myRelay
            )
        )
        return NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = NostrEventKind.SUPERVISED_INVITE,
            content = payload,
            tags = listOf(listOf("p", invite.peerPubkey)),
            crypto = crypto
        )
    }

    private companion object {
        /** An invite older than this proposes a supervision the user has moved past. */
        const val MAX_INVITE_AGE_MS = 24 * 60 * 60_000L

        /** One per peer in practice; this only bounds a pathological backlog. */
        const val MAX_PENDING = 32
    }
}

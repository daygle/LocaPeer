package com.locapeer.invite

import android.content.Context
import com.locapeer.R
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
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "TrackResponse"

/**
 * Builds and publishes TRACK_ACCEPT / TRACK_DECLINE responses. One implementation for
 * the places that answer a track request: the incoming-request screen, the pending
 * requests list, the notification decline action, and the auto-promote in ContactEvents.
 *
 * The answer is recorded before it is published and kept until it has been handed to the
 * relay client, so a reply that could not be built (a key or crypto failure) or was cut off by
 * a process death right after the request was cleared is retried at the next start or
 * reconnect instead of being dropped. Once handed over, the client's persistent outbox keeps
 * it until a relay takes it; no relay acknowledgement is awaited here.
 * Both answers matter: an accept is the requester's only way of learning the add landed, and a
 * decline is the only way of learning it did not. One answer per peer, so a later decision
 * replaces an earlier unsent one instead of delivering a contradictory pair.
 */
@Singleton
class TrackResponseSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences,
) {
    /** An answer owed to a requester; [acceptedRole] is null for a decline. */
    @Serializable
    data class PendingResponse(
        val peerPubkey: String,
        val peerRelay: String,
        /** The role granted by an accept, or null when this is a decline. */
        val acceptedRole: String? = null,
        /** Decline only: tells the requester whether to keep the contact. */
        val isRoleChange: Boolean = false,
        /** When the answer was recorded; 0 for a record written by an older build. */
        val recordedAt: Long = 0
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = backgroundScope("TrackResponse")
    private val queue = DurableRelayQueue(
        tag = TAG,
        relayClient = relayClient,
        serializer = PendingResponse.serializer(),
        read = prefs::getPendingTrackResponsesJson,
        write = prefs::setPendingTrackResponsesJson,
        // A requester who gave up on the answer days ago cannot use it, and retrying it on every
        // reconnect forever would keep publishing to a device that may be gone.
        prune = { answers, now ->
            answers.unexpired(now, MAX_ANSWER_AGE_MS, MAX_PENDING, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) }
        },
        relayUrl = { it.peerRelay },
        buildEvent = ::buildEvent,
    )

    init {
        val _ = scope.onRelayReachable(relayClient, TAG) { queue.retryAll() }
    }

    /**
     * Publish a TRACK_ACCEPT granting [acceptedRole], connecting to [recipientRelay]
     * first (when known) so the response reaches the requester's relay. A publish that
     * fails does not throw: the answer stays queued and is resent on its own.
     */
    suspend fun sendAccept(recipientPubkey: String, recipientRelay: String, acceptedRole: String) {
        answer(
            PendingResponse(
                peerPubkey = recipientPubkey,
                peerRelay = recipientRelay,
                acceptedRole = acceptedRole,
                recordedAt = System.currentTimeMillis()
            )
        )
    }

    /**
     * Publish a TRACK_DECLINE; [isRoleChange] tells the requester whether to keep the contact.
     * Durable for the same reason as an accept: a decline dropped on a failed publish leaves
     * the requester waiting on an answer that will never come.
     */
    suspend fun sendDecline(recipientPubkey: String, recipientRelay: String, isRoleChange: Boolean) {
        answer(
            PendingResponse(
                peerPubkey = recipientPubkey,
                peerRelay = recipientRelay,
                acceptedRole = null,
                isRoleChange = isRoleChange,
                recordedAt = System.currentTimeMillis()
            )
        )
    }

    /** Record the answer, then try to send it. */
    private suspend fun answer(response: PendingResponse) {
        queue.update { pending -> pending.filterNot { it.peerPubkey == response.peerPubkey } + response }
        val _ = queue.deliver(response)
    }

    private suspend fun buildEvent(response: PendingResponse): NostrEvent {
        val (_, pubHex) = keyManager.ensureKeypair()
        val acceptedRole = response.acceptedRole
        val payload = if (acceptedRole != null) {
            json.encodeToString(
                TrackAcceptPayload(
                    acceptorPublicKeyHex = pubHex,
                    acceptorDisplayName = displayNameOrFallback(),
                    acceptorDeviceId = pubHex,
                    acceptorRelayUrl = relayClient.advertisedRelay(),
                    acceptedRole = acceptedRole
                )
            )
        } else {
            json.encodeToString(
                TrackDeclinePayload(
                    declinerPublicKeyHex = pubHex,
                    declinerDisplayName = displayNameOrFallback(),
                    declinerDeviceId = pubHex,
                    isRoleChange = response.isRoleChange
                )
            )
        }
        return NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = if (acceptedRole != null) NostrEventKind.TRACK_ACCEPT else NostrEventKind.TRACK_DECLINE,
            content = payload,
            tags = listOf(listOf("p", response.peerPubkey)),
            crypto = crypto
        )
    }

    private suspend fun displayNameOrFallback(): String =
        prefs.settings.first().displayName.ifBlank { context.getString(R.string.notif_someone) }

    private companion object {
        /** An answer older than this belongs to a request the requester has given up on. */
        const val MAX_ANSWER_AGE_MS = 24 * 60 * 60_000L

        /** One per peer in practice; this only bounds a pathological backlog. */
        const val MAX_PENDING = 32
    }
}

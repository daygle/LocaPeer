package com.locapeer.supervised

import android.util.Log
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
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Sends the answer to a supervision invite (kind 1062) - decline, or a refusal because this
 * device is already supervised - so the supervisor's "Supervise" switch does not stay
 * on for a device that never agreed.
 *
 * The answer is written to disk BEFORE it is published and cleared once the publish call
 * returns. A publish that throws (a build/encrypt error) or a process death right after the
 * notification action therefore leaves it to be replayed whenever a relay becomes reachable,
 * including at the next start.
 *
 * A successful publish only means the event was handed to [NostrRelayClient], which sends it
 * or keeps it in its persistent outbox until a relay takes it; no relay acknowledgement is
 * awaited here. The record covers what the outbox cannot: a process death before the
 * hand-off, or a build/encrypt failure.
 *
 * Accepting an invite does not go through this path: it sends a register request instead,
 * whose retry lives in SupervisedModeManager.
 */
@Singleton
class SupervisionInviteResponder @Inject constructor(
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences
) {
    /** A decision recorded before publishing, so an outage or a crash cannot lose it. */
    @Serializable
    data class PendingInviteResponse(
        val supervisorPubkey: String,
        val accepted: Boolean,
        val recordedAt: Long = 0
    )

    private val scope = backgroundScope("SupervisionInviteResponse")
    private val json = Json { ignoreUnknownKeys = true }
    private val queue = DurableRelayQueue(
        tag = TAG,
        relayClient = relayClient,
        serializer = PendingInviteResponse.serializer(),
        read = prefs::getPendingSupervisionInviteResponsesJson,
        write = prefs::setPendingSupervisionInviteResponsesJson,
        prune = { answers, now ->
            answers.unexpired(now, MAX_ANSWER_AGE_MS, MAX_PENDING, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) }
        },
        buildEvent = ::buildEvent,
    )

    init {
        val _ = scope.onRelayReachable(relayClient, TAG) { queue.retryAll() }
    }

    /**
     * Store the answer, then try to send it. Safe to call from a broadcast receiver: the
     * record is made here, and anything left unsent stays owed across reconnects and restarts.
     */
    suspend fun respond(supervisorPubkey: String, accepted: Boolean) {
        val response = PendingInviteResponse(supervisorPubkey, accepted, System.currentTimeMillis())
        try {
            try {
                // One answer per supervisor: a later decision replaces the earlier, unsent one
                // instead of sending a contradictory pair.
                queue.update { pending -> pending.filterNot { it.supervisorPubkey == supervisorPubkey } + response }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to record supervision invite response", e)
                queue.sendUnstored(response)
                return
            }
            queue.retryAll()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send supervision invite response", e)
        }
    }

    /**
     * Drop a not-yet-published answer to [supervisorPubkey], because the user agreed to be
     * supervised after all. A decline sent later would end the supervision on the supervisor's
     * side while this device still counts as supervised. Never throws for a failed write: the
     * agreement itself must still go out.
     */
    suspend fun cancel(supervisorPubkey: String) {
        try {
            queue.update { pending -> pending.filterNot { it.supervisorPubkey == supervisorPubkey } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to withdraw a supervision invite response", e)
        }
    }

    private suspend fun buildEvent(response: PendingInviteResponse): NostrEvent {
        val (_, pubHex) = keyManager.ensureKeypair()
        val payload = json.encodeToString(
            SupervisedInviteResponsePayload(
                devicePubkeyHex = pubHex,
                accepted = response.accepted
            )
        )
        return NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = NostrEventKind.SUPERVISED_INVITE_RESPONSE,
            content = payload,
            tags = listOf(listOf("p", response.supervisorPubkey)),
            crypto = crypto
        )
    }

    private companion object {
        const val TAG = "SupervisionInviteResponse"

        /** An answer older than this belongs to an invitation the supervisor has given up on. */
        const val MAX_ANSWER_AGE_MS = 24 * 60 * 60_000L

        /** One per supervisor in practice; this only bounds a pathological backlog. */
        const val MAX_PENDING = 16
    }
}

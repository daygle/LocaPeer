package com.locapeer.supervised

import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerDao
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
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "SupervisionResponse"

/**
 * Sends the supervisor's answers to supervised devices (register accept/decline) with a
 * durable record, so an answer whose publish failed - or was interrupted by a process death -
 * is sent again on the next start instead of leaving the supervisor supervising a device that
 * never learned it was accepted.
 *
 * An answer is recorded BEFORE the supervisor changes any of its own state, and cleared once
 * it has been handed to the relay client, whose persistent outbox keeps it until a relay takes
 * it (no relay acknowledgement is awaited here). For an accept, the record also tracks whether the sharing
 * configuration was applied, so a crash between recording and configuring is finished on the
 * next start instead of announcing a supervision the supervisor never wrote down.
 *
 * A record expires after [MAX_ANSWER_AGE_MS]: an answer the requesting device has long stopped
 * waiting for cannot become useful again, and retrying it on every reconnect forever would
 * keep publishing to a device that may no longer exist.
 */
@Singleton
class SupervisionResponseSender @Inject constructor(
    private val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val peerDao: PeerDao,
) {
    @Serializable
    data class PendingResponse(
        val requesterPubkey: String,
        val requesterRelay: String,
        val accepted: Boolean,
        /** The echoed request time; null when the requesting build is older. */
        val requestCreatedAt: Long? = null,
        /** Accept only: the supervisor's own flags/role for this device are already written. */
        val configApplied: Boolean = false,
        /** When the answer was recorded; 0 for a record written by an older build. */
        val recordedAt: Long = 0
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = backgroundScope("SupervisionResponse")
    private val queue = DurableRelayQueue(
        tag = TAG,
        relayClient = relayClient,
        serializer = PendingResponse.serializer(),
        read = prefs::getPendingRegisterResponsesJson,
        write = prefs::setPendingRegisterResponsesJson,
        prune = { answers, now ->
            answers.unexpired(now, MAX_ANSWER_AGE_MS, Int.MAX_VALUE, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) }
        },
        same = ::sameRecord,
        relayUrl = { it.requesterRelay },
        buildEvent = ::buildEvent,
    )

    init {
        val _ = scope.onRelayReachable(relayClient, TAG) {
            queue.retryAll { !it.accepted || it.configApplied || configure(it) }
        }
    }

    /**
     * Accept: record first, then configure, then publish. Returns true only when the answer
     * was handed to the relay client; false means it is still owed and will be retried (the
     * local configuration may not have been applied yet, so the device is not supervised).
     */
    suspend fun accept(requesterPubkey: String, requesterRelay: String, requestCreatedAt: Long?): Boolean {
        val response = record(requesterPubkey, requesterRelay, true, requestCreatedAt, configApplied = false)
        if (!configure(response)) return false
        return queue.deliver(response)
    }

    /**
     * Decline: nothing local to apply, so the answer is recorded already complete. Returns true
     * only when the answer was published; false means it stays queued for the next retry.
     */
    suspend fun decline(requesterPubkey: String, requesterRelay: String, requestCreatedAt: Long?): Boolean =
        queue.deliver(record(requesterPubkey, requesterRelay, false, requestCreatedAt, configApplied = true))

    /**
     * Applies an accept's own side. On a failure the record stays unconfigured: the next pass
     * finishes it, and only then is the device told that it is supervised.
     */
    private suspend fun configure(response: PendingResponse): Boolean = try {
        // A contact removed since they asked can't be supervised: writing the settings would leave
        // some for nobody, and turn supervision on by itself if they are added again.
        val known = peerDao.getPeer(response.requesterPubkey) != null
        if (known) {
            applyAcceptConfiguration(response.requesterPubkey)
            queue.update { pending -> pending.map { if (sameRecord(it, response)) it.copy(configApplied = true) else it } }
        } else {
            queue.update { pending -> pending.filterNot { sameRecord(it, response) } }
        }
        known
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Failed to apply supervised-mode configuration", e)
        false
    }

    private suspend fun record(
        requesterPubkey: String,
        requesterRelay: String,
        accepted: Boolean,
        requestCreatedAt: Long?,
        configApplied: Boolean,
    ): PendingResponse {
        val response = PendingResponse(
            requesterPubkey,
            requesterRelay,
            accepted,
            requestCreatedAt,
            configApplied,
            recordedAt = System.currentTimeMillis(),
        )
        // Same requester + request time is one answer: a retried request or a second tap must not
        // queue two.
        queue.update { pending -> pending.filterNot { key(it) == key(response) } + response }
        return response
    }

    /**
     * Supervision is only meaningful if the supervisor records it too, and only works if the
     * supervisor's peer receives the device's heartbeats - hence the role promotion.
     */
    private suspend fun applyAcceptConfiguration(requesterPubkey: String) {
        sharingConfigDao.edit(requesterPubkey) {
            it.copy(isMySupervised = true, notifyOnMissedHeartbeat = true)
        }
        peerDao.enableReceive(requesterPubkey)
        prefs.setSupervisionStartedAt(requesterPubkey, System.currentTimeMillis() / 1000)
    }

    private suspend fun buildEvent(response: PendingResponse): NostrEvent {
        val (_, pubHex) = keyManager.ensureKeypair()
        val payload = json.encodeToString(
            SupervisedRegisterResponsePayload(
                devicePubkeyHex = response.requesterPubkey,
                accepted = response.accepted,
                requestCreatedAt = response.requestCreatedAt
            )
        )
        return NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = if (response.accepted) NostrEventKind.SUPERVISED_REGISTER_ACCEPT
                   else NostrEventKind.SUPERVISED_REGISTER_DECLINE,
            content = payload,
            tags = listOf(listOf("p", response.requesterPubkey)),
            crypto = crypto
        )
    }

    private fun key(response: PendingResponse) =
        "${response.requesterPubkey}:${response.requestCreatedAt ?: 0L}"

    /** Same queued answer, including when/where it was recorded and its decision. */
    private fun sameRecord(a: PendingResponse, b: PendingResponse): Boolean =
        key(a) == key(b) && a.recordedAt == b.recordedAt &&
            a.accepted == b.accepted && a.requesterRelay == b.requesterRelay

    private companion object {
        /** Answers older than this belong to requests the device has given up on. */
        const val MAX_ANSWER_AGE_MS = 24 * 60 * 60_000L
    }
}

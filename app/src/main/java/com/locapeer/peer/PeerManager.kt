package com.locapeer.peer

import android.content.Context
import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.messaging.MediaCache
import com.locapeer.proximity.ProximityEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.dao.ProximityAlertDao
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PeerManager"

/**
 * True when removing [removedDeviceId] also has to end supervised mode here.
 *
 * The removal callers refuse an ACTIVE supervisor, so in practice this covers a pending
 * registration: clearing the flags (clearSupervisedMode records the withdrawal first) lets a
 * late accept be declined instead of silently dropped, and lets the device accept a new
 * supervisor. Leaving the flags set would keep the device "supervised" by a contact it no
 * longer has.
 */
internal fun endsSupervisionWhenRemoved(
    supervisedModeEnabled: Boolean,
    supervisorPubkey: String,
    removedDeviceId: String
): Boolean = supervisedModeEnabled && supervisorPubkey.isNotEmpty() &&
    supervisorPubkey.equals(removedDeviceId, ignoreCase = true)

@Serializable
data class PeerRemovedPayload(val removedByDeviceId: String)

@Serializable
data class DataDeletionPayload(val senderPubKeyHex: String)

@Singleton
class PeerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val peerDao: PeerDao,
    private val heartbeatDao: HeartbeatDao,
    private val messageDao: MessageDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val circleDao: CircleDao,
    private val geofenceAssignmentDao: GeofenceAssignmentDao,
    private val proximityAlertDao: ProximityAlertDao,
    private val pendingRequestDao: PendingRequestDao,
    private val pendingMessageDao: PendingMessageDao,
    private val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val geofenceEngine: GeofenceEngine,
    private val proximityEngine: ProximityEngine
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * True when [deviceId] is the user's supervisor and supervised mode is active. The
     * user can't unilaterally remove their supervisor while supervised - that would end
     * supervision from a screen the settings gate doesn't cover. This is the hard
     * backstop behind the disabled UI; lifting supervised mode (gated in Settings behind
     * the supervisor's approval) is the only way to release it. A PEER_REMOVED *from*
     * the supervisor still cleans up normally (see handleRemovalByPeer), since the
     * supervisor is allowed to end the relationship.
     */
    private suspend fun isProtectedSupervisor(deviceId: String): Boolean {
        val settings = prefs.settings.first()
        return settings.supervisionActive &&
            settings.supervisorPubkey.equals(deviceId, ignoreCase = true)
    }

    /** True when [deviceId] is the supervisor this device has requested or is under. */
    private suspend fun isSupervisor(deviceId: String): Boolean {
        val settings = prefs.settings.first()
        return endsSupervisionWhenRemoved(
            settings.supervisedModeEnabled, settings.supervisorPubkey, deviceId
        )
    }

    /**
     * Delete every local trace of a contact. Centralised so all three removal paths
     * (we remove them, we remove ourselves from them, they remove us) wipe the same
     * set of per-peer rows - previously each path cleaned a different subset, leaving
     * message history, geofence assignments or proximity alerts behind to reactivate
     * if the contact was ever re-added.
     */
    private suspend fun wipeAllPeerData(deviceId: String) {
        // Removing the supervisor ends supervision. clearSupervisedMode records the withdrawn
        // request first, so a late accept from them is still declined, and a new supervisor
        // can be accepted instead of the device staying supervised by a removed contact.
        val endedSupervision = isSupervisor(deviceId)
        if (endedSupervision) {
            prefs.clearSupervisedMode()
            Log.i(TAG, "Supervised mode ended: supervisor $deviceId was removed")
        }
        peerDao.deletePeerById(deviceId)
        heartbeatDao.deleteAllForDevice(deviceId)
        messageDao.deleteAllForPeer(deviceId)
        // Reactions to their messages (circle messages in particular) would otherwise be
        // left behind by the message deletion above.
        messageReactionDao.deleteOrphans()
        sharingConfigDao.deleteForPeer(deviceId)
        // Drop them from every circle too, or future circle messages / circle location
        // shares would keep fanning out individually-encrypted copies to their pubkey.
        circleDao.removeMemberFromAllCircles(deviceId)
        // Per-contact tracking config keyed by device id: without these a re-added
        // contact silently reactivates geofences/proximity alerts the user set up before.
        geofenceAssignmentDao.deleteForTrackedDevice(deviceId)
        proximityAlertDao.deleteForPeer(deviceId)
        pendingRequestDao.deleteByPubkey(deviceId)
        // Queued events addressed to them: messages, reactions and alerts still waiting for a
        // relay must not reach a contact the user has just removed. The relay client only clears
        // a queue with the relay itself, which is still in use when it is shared with other
        // contacts, and nothing else here removes a row. PEER_REMOVED and the two deletion
        // requests are kept: they are how the contact learns the relationship ended, and a
        // removal while the relay is down queues them just before this purge runs.
        pendingMessageDao.deleteForPubkey(
            pubkey = deviceId,
            keepPeerRemoved = PendingMessageDao.kindPattern(NostrEventKind.PEER_REMOVED),
            keepDeleteMessages = PendingMessageDao.kindPattern(NostrEventKind.DELETE_MY_MESSAGES),
            keepDeleteLocation = PendingMessageDao.kindPattern(NostrEventKind.DELETE_MY_LOCATION)
        )
        com.locapeer.subscriber.PeerQuietPeriods.clear(context, deviceId)
        prefs.setSupervisionInviteAwaiting(deviceId, false)
        // Per-contact records outside the tables above: the missed-alert marker, and the
        // withdrawn registrations of a contact that is not the supervisor just withdrawn
        // above (those must stay, so their late accept can still be declined).
        if (!endedSupervision) prefs.forgetWithdrawnSupervisionRequestsFor(deviceId)
        com.locapeer.subscriber.clearMissedHeartbeatAlertState(context, deviceId)
        // A re-added contact starts with the default (respect the announced pause).
        prefs.setRespectPlannedPauses(deviceId, true)
        // Their messages, alerts and requests would otherwise stay in the tray, opening a
        // contact that no longer exists.
        com.locapeer.util.AppNotifications.cancelForContact(context, deviceId)
        // Drop any decrypted media we cached to view/play from this contact.
        MediaCache.forgetDeletedMedia(context)
        // Purge the engines' in-memory mirrors (inside/outside, nearby state,
        // notification cooldowns) so a contact re-added with the same pubkey
        // starts from a clean seed instead of inheriting pre-removal state.
        geofenceEngine.onPeerRemoved(deviceId)
        proximityEngine.onPeerRemoved(deviceId)
    }

    /** Notify the peer, then remove them and all their data locally. Returns false
     *  (a no-op) when blocked because the peer is the active supervisor. */
    suspend fun removePeer(deviceId: String): Boolean {
        if (isProtectedSupervisor(deviceId)) {
            Log.w(TAG, "Refusing to remove supervisor $deviceId while supervised mode is active")
            return false
        }
        notifyPeerRemoved(deviceId)
        wipeAllPeerData(deviceId)
        return true
    }

    /**
     * Send DELETE_MY_MESSAGES + DELETE_MY_LOCATION to the peer and remove ourselves
     * from their contact list, then delete their data locally too.
     */
    suspend fun removeSelfFromPeer(deviceId: String): Boolean {
        if (isProtectedSupervisor(deviceId)) {
            Log.w(TAG, "Refusing to remove self from supervisor $deviceId while supervised mode is active")
            return false
        }
        sendDeleteMyMessages(deviceId)
        sendDeleteMyLocation(deviceId)
        notifyPeerRemoved(deviceId)
        // Also clean up locally - peer agreed to mutual tracking, so remove them here too
        wipeAllPeerData(deviceId)
        return true
    }

    /** Purge all messages we sent to a specific peer on their device. */
    suspend fun sendDeleteMyMessages(deviceId: String) {
        sendDataEvent(deviceId, NostrEventKind.DELETE_MY_MESSAGES)
    }

    /** Purge all location data we sent to a specific peer on their device. */
    suspend fun sendDeleteMyLocation(deviceId: String) {
        sendDataEvent(deviceId, NostrEventKind.DELETE_MY_LOCATION)
    }

    /** Called when we receive a PEER_REMOVED event - remove the sender silently. */
    suspend fun handleRemovalByPeer(senderDeviceId: String) {
        // The supervisor ending the relationship ends supervision: they have dropped this
        // device too and ignore its unlock requests, so staying supervised would lock the
        // gated settings for good. wipeAllPeerData applies that shared rule.
        wipeAllPeerData(senderDeviceId)
        Log.i(TAG, "Removed peer $senderDeviceId after they removed us")
    }

    /** Called when we receive DELETE_MY_MESSAGES - wipe all messages sent by that pubkey. */
    suspend fun handleDeleteMyMessages(senderPubKeyHex: String) {
        messageDao.deleteAllFromSender(senderPubKeyHex)
        // Unlike a 1:1 thread delete, this also removes the sender's circle messages, whose
        // per-member reactions would otherwise linger as orphans.
        messageReactionDao.deleteOrphans()
        MediaCache.forgetDeletedMedia(context)
        Log.i(TAG, "Deleted all messages from $senderPubKeyHex at their request")
    }

    /** Called when we receive DELETE_MY_LOCATION - wipe all heartbeats from that device. */
    suspend fun handleDeleteMyLocation(senderDeviceId: String) {
        heartbeatDao.deleteAllForDevice(senderDeviceId)
        Log.i(TAG, "Deleted all location data from $senderDeviceId at their request")
    }

    private suspend fun sendDataEvent(deviceId: String, kind: Int) {
        try {
            val peer = peerDao.getPeer(deviceId) ?: return
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val payload = DataDeletionPayload(senderPubKeyHex = pubHex)
            val encrypted = crypto.nip44Encrypt(
                crypto.hexToBytes(privHex),
                peer.publicKeyHex,
                json.encodeToString(payload)
            )
            val event = NostrEvent.build(
                privKeyHex = privHex,
                pubKeyHex = pubHex,
                kind = kind,
                content = encrypted,
                tags = listOf(listOf("p", peer.publicKeyHex)),
                crypto = crypto
            )
            relayClient.publishEvent(event)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send data deletion event (kind=$kind)", e)
        }
    }

    /**
     * Tell the peer that we removed them. A failed publish is not fatal: the relay client
     * keeps undeliverable events in its persistent outbox and sends them when a relay comes
     * back. Only a gone peer row or a crypto failure loses the notice, and that is logged.
     */
    private suspend fun notifyPeerRemoved(deviceId: String) {
        try {
            val peer = peerDao.getPeer(deviceId) ?: return
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val payload = PeerRemovedPayload(removedByDeviceId = pubHex)
            val encrypted = crypto.nip44Encrypt(
                crypto.hexToBytes(privHex),
                peer.publicKeyHex,
                json.encodeToString(payload)
            )
            val event = NostrEvent.build(
                privKeyHex = privHex,
                pubKeyHex = pubHex,
                kind = NostrEventKind.PEER_REMOVED,
                content = encrypted,
                tags = listOf(listOf("p", peer.publicKeyHex)),
                crypto = crypto
            )
            relayClient.publishEvent(event)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send peer removal notification", e)
        }
    }
}

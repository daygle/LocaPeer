package com.locapeer.peer

import android.content.Context
import android.util.Log
import com.locapeer.beacon.LiveViewRegistry
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.messaging.AttachmentDrafts
import com.locapeer.messaging.MediaCache
import com.locapeer.proximity.ProximityEngine
import com.locapeer.sharing.mayBeSupervisedBy
import dagger.hilt.android.qualifiers.ApplicationContext
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.dao.ProximityAlertDao
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.supervised.ContactAddApprovalManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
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
    private val geofenceAnnouncementDao: com.locapeer.data.dao.GeofenceAnnouncementDao,
    private val proximityAlertDao: ProximityAlertDao,
    private val pendingRequestDao: PendingRequestDao,
    private val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val geofenceEngine: GeofenceEngine,
    private val proximityEngine: ProximityEngine,
    private val outdatedContacts: OutdatedContacts,
    private val contactAdds: ContactAddApprovalManager,
    private val liveViewRegistry: LiveViewRegistry,
    private val attachmentDrafts: AttachmentDrafts,
    private val notificationRecordDao: com.locapeer.data.dao.NotificationRecordDao,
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
    private suspend fun isProtectedSupervisor(deviceId: String): Boolean =
        prefs.settings.first().mayBeSupervisedBy(deviceId)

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
        // Read before the row is deleted: the alerts that arrive on the wire are tagged with
        // the contact's public key, so clearing the tray needs both identifiers.
        val publicKeyHex = peerDao.getPeer(deviceId)?.publicKeyHex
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
        // Reactions to the messages deleted just above would otherwise be left behind. Reactions
        // this contact left on a circle's messages are keyed by the circle, not by their pubkey,
        // and stay.
        messageReactionDao.deleteOrphans()
        sharingConfigDao.deleteForPeer(deviceId)
        // Drop them from every circle too, or future circle messages / circle location
        // shares would keep fanning out individually-encrypted copies to their pubkey.
        circleDao.removeMemberFromAllCircles(deviceId)
        // Per-contact tracking config keyed by device id: without these a re-added
        // contact silently reactivates geofences/proximity alerts the user set up before.
        geofenceAssignmentDao.deleteForTrackedDevice(deviceId)
        geofenceAnnouncementDao.deleteForRecipient(deviceId)
        proximityAlertDao.deleteForPeer(deviceId)
        notificationRecordDao.deleteForContact(publicKeyHex ?: deviceId)
        pendingRequestDao.deleteByPubkey(deviceId)
        // Queued events addressed to them: messages, reactions and alerts still waiting for a
        // relay must not reach a contact the user has just removed. The relay client owns the
        // outbox, so it does the purge and holds its own writes still while it runs; a removal
        // notice or deletion request queued just before this stays, since it is how the contact
        // learns the relationship ended.
        relayClient.purgeQueuedFor(deviceId)
        com.locapeer.subscriber.PeerQuietPeriods.clear(context, deviceId)
        com.locapeer.subscriber.DeletedLocations.clear(context, deviceId)
        com.locapeer.subscriber.SeenArrivals.clear(context, publicKeyHex ?: deviceId)
        com.locapeer.subscriber.SosAlerts.clear(context, publicKeyHex ?: deviceId)
        com.locapeer.subscriber.SosEnds.clear(context, publicKeyHex ?: deviceId)
        prefs.setSupervisionInviteAwaiting(deviceId, false)
        prefs.setSupervisionStartedAt(deviceId, null)
        // Per-contact records outside the tables above: the missed-alert marker, and the
        // withdrawn registrations of a contact that is not the supervisor just withdrawn
        // above (those must stay, so their late accept can still be declined).
        if (!endedSupervision) prefs.forgetWithdrawnSupervisionRequestsFor(deviceId)
        com.locapeer.subscriber.clearMissedHeartbeatAlertState(context, deviceId)
        // A re-added contact starts with the defaults: announced pauses respected, not muted.
        prefs.setRespectPlannedPauses(deviceId, true)
        prefs.setConversationMuted(AppPreferences.peerMuteKey(deviceId), false)
        outdatedContacts.forget(publicKeyHex ?: deviceId)
        // Their messages, alerts and requests would otherwise stay in the tray, opening a
        // contact that no longer exists.
        com.locapeer.util.AppNotifications.cancelForContact(context, deviceId, publicKeyHex)
        // What was typed or picked for them but not sent, with any photo taken for it.
        attachmentDrafts.forget(context, deviceId)
        // Drop any decrypted media we cached to view/play from this contact.
        MediaCache.forgetDeletedMedia(context)
        // Purge the engines' in-memory mirrors (inside/outside, nearby state,
        // notification cooldowns) so a contact re-added with the same pubkey
        // starts from a clean seed instead of inheriting pre-removal state.
        geofenceEngine.onPeerRemoved(deviceId)
        proximityEngine.onPeerRemoved(deviceId)
        // If they were watching live, stop pulsing at the live rate for them.
        liveViewRegistry.revoke(publicKeyHex ?: deviceId)
        // An add still waiting for the supervisor would bring them back once approved. Last, so
        // that a failure to read that queue leaves nothing else behind.
        contactAdds.forgetContact(publicKeyHex ?: deviceId)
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

    /** Purge all messages we sent to a specific peer on their device. False when that can't be asked. */
    suspend fun sendDeleteMyMessages(deviceId: String): Boolean =
        sendDataEvent(deviceId, NostrEventKind.DELETE_MY_MESSAGES)

    /** Purge all location data we sent to a specific peer on their device. False when that can't be asked. */
    suspend fun sendDeleteMyLocation(deviceId: String): Boolean =
        sendDataEvent(deviceId, NostrEventKind.DELETE_MY_LOCATION)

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
        // Past alerts say where they were too.
        notificationRecordDao.deleteForContact(senderDeviceId)
        Log.i(TAG, "Deleted all location data from $senderDeviceId at their request")
    }

    /** False when the contact is gone or the event can't be made. A sent one waits for a relay. */
    private suspend fun sendDataEvent(deviceId: String, kind: Int): Boolean =
        try {
            val peer = peerDao.getPeer(deviceId) ?: return false
            val (_, pubHex) = keyManager.ensureKeypair()
            val payload = DataDeletionPayload(senderPubKeyHex = pubHex)
            val event = NostrEvent.rumor(
                pubKeyHex = pubHex,
                kind = kind,
                content = json.encodeToString(payload),
                tags = listOf(listOf("p", peer.publicKeyHex)),
                crypto = crypto
            )
            relayClient.publishEvent(event)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send data deletion event (kind=$kind)", e)
            false
        }

    /**
     * Tell the peer that we removed them. A failed publish is not fatal: the relay client
     * keeps undeliverable events in its persistent outbox and sends them when a relay comes
     * back. Only a gone peer row or a crypto failure loses the notice, and that is logged.
     */
    private suspend fun notifyPeerRemoved(deviceId: String) {
        try {
            val peer = peerDao.getPeer(deviceId) ?: return
            val (_, pubHex) = keyManager.ensureKeypair()
            val payload = PeerRemovedPayload(removedByDeviceId = pubHex)
            val event = NostrEvent.rumor(
                pubKeyHex = pubHex,
                kind = NostrEventKind.PEER_REMOVED,
                content = json.encodeToString(payload),
                tags = listOf(listOf("p", peer.publicKeyHex)),
                crypto = crypto
            )
            relayClient.publishEvent(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send peer removal notification", e)
        }
    }
}

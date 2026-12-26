package com.locapeer.subscriber

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PendingRequestEntity
import com.locapeer.peer.DataDeletionPayload
import com.locapeer.peer.PeerManager
import com.locapeer.peer.PeerRemovedPayload
import com.locapeer.invite.ACTION_TRACK_DECLINE
import com.locapeer.invite.EXTRA_IS_ROLE_CHANGE
import com.locapeer.invite.EXTRA_REQUESTED_ROLE
import com.locapeer.invite.EXTRA_SENDER_NAME
import com.locapeer.invite.EXTRA_SENDER_PUBKEY
import com.locapeer.invite.EXTRA_SENDER_RELAY
import com.locapeer.invite.TrackRequestPayload
import com.locapeer.invite.TrackRequestReceiver
import com.locapeer.invite.peerRelayUrlOrEmpty
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrRelayClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ContactEvents"
// Tolerance for inter-device clock skew when rejecting a peer command timestamped
// before we added the contact (see isStalePeerCommand). Generous enough to absorb
// real skew, far tighter than the days-old replays it is meant to block.
private const val CONTROL_CLOCK_SKEW_MS = 24 * 60 * 60_000L
// Flood cap: a stranger cycling keys can send unlimited signed-but-unsolicited track requests
// (each a notification + a row). Above this total, further NEW ones are dropped silently until
// the user clears the backlog. Existing-contact role changes are exempt.
private const val MAX_PENDING_TRACK_REQUESTS = 30
// Cap on the sender-suggested role carried by a track request. Real values are a few characters,
// but the value is persisted in the pending-request row and read back by the review list and the
// decline intent, so an over-long peer-chosen string must be bounded like the name and relay URL
// next to it (see processTrackRequest).
private const val MAX_REQUESTED_ROLE_CHARS = 32
const val NOTIF_ID_TRACK_REQUEST = 20000
private const val NOTIF_ID_ACCEPT = 30000
private const val NOTIF_ID_DECLINE = 40000

/** Never turn receive-only access into outbound location sharing without consent. */
internal fun shouldReviewTrackRequest(existingRole: String?, isRoleChange: Boolean): Boolean =
    if (isRoleChange) existingRole != null
    else existingRole != PeerEntity.ROLE_SEND && existingRole != PeerEntity.ROLE_SEND_RECEIVE

/**
 * Our location role after a contact's TRACK_ACCEPT granting them [acceptedRole]. The acceptor
 * decides whether they send to us (our RECEIVE), but sending OUR location is only ever enabled
 * locally (scanning an invite, or the per-contact send toggle). So an accept can keep or drop
 * our SEND, never add it: otherwise any existing contact could switch on sharing of our
 * location with an unsolicited accept.
 */
internal fun roleAfterTrackAccept(currentRole: String, acceptedRole: String?): String {
    // Their RECEIVE is our SEND and vice versa; a missing or unknown value means they accepted both.
    val theyReceive = acceptedRole != PeerEntity.ROLE_SEND && acceptedRole != PeerEntity.ROLE_NONE
    val theySend = acceptedRole != PeerEntity.ROLE_RECEIVE && acceptedRole != PeerEntity.ROLE_NONE
    val weSent = currentRole == PeerEntity.ROLE_SEND || currentRole == PeerEntity.ROLE_SEND_RECEIVE
    val send = theyReceive && weSent
    return when {
        send && theySend -> PeerEntity.ROLE_SEND_RECEIVE
        send -> PeerEntity.ROLE_SEND
        theySend -> PeerEntity.ROLE_RECEIVE
        else -> PeerEntity.ROLE_NONE
    }
}

/** Handles track requests and their answers, and contacts removing themselves or their data. */
@Singleton
class ContactEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val relayClient: NostrRelayClient,
    private val peerDao: PeerDao,
    private val pendingRequestDao: PendingRequestDao,
    private val notificationManager: NotificationManager,
    private val peerManager: PeerManager,
    private val heartbeatStore: HeartbeatStore,
    private val notificationHistory: com.locapeer.notifications.NotificationHistory,
    private val messageNotifier: com.locapeer.messaging.MessageNotifier
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Freshness gate for the irreversible peer commands (PEER_REMOVED, DELETE_MY_MESSAGES,
     * DELETE_MY_LOCATION), which - unlike the supervision handlers - carry out a
     * destructive local action with no undo. The signature proves the sender, but a
     * relay can redeliver an old signed event once it falls out of the 2,000-id dedup
     * cache (or after a reinstall), which would silently wipe a since-re-added contact
     * and their data. A command timestamped before we added this contact cannot be
     * legitimate; [CONTROL_CLOCK_SKEW_MS] absorbs honest inter-device clock skew so a
     * genuine command sent moments after the relationship formed still applies.
     */
    private fun isStalePeerCommand(event: NostrEvent, peer: PeerEntity): Boolean {
        // Compare in seconds so an extreme timestamp cannot overflow milliseconds and wrap into
        // the accepted range.
        val skewSec = CONTROL_CLOCK_SKEW_MS / 1000L
        val eventSec = event.createdAt
        if (eventSec < peer.addedAt / 1000L - skewSec) {
            Log.w(TAG, "Ignoring stale peer command kind=${event.kind} from ${event.pubkey}: " +
                "event=${eventSec}s addedAt=${peer.addedAt}")
            return true
        }
        // A far-future timestamp would otherwise keep a replay valid indefinitely.
        if (eventSec > System.currentTimeMillis() / 1000L + skewSec) {
            Log.w(TAG, "Ignoring far-future peer command kind=${event.kind} from ${event.pubkey}")
            return true
        }
        return false
    }

    suspend fun processPeerRemoved(event: NostrEvent) {
        // Only act if we know this peer - ignore unknown senders
        val peer = peerDao.getPeer(event.pubkey) ?: return
        if (isStalePeerCommand(event, peer)) return
        val payload = try {
            json.decodeFromString<PeerRemovedPayload>(event.content)
        } catch (e: Exception) { return }
        // The signed event key authenticates the sender; the payload field is only checked
        // for agreement, so a payload that names another key cannot speak for it.
        if (payload.removedByDeviceId.isNotEmpty() &&
            !payload.removedByDeviceId.equals(event.pubkey, ignoreCase = true)) return
        heartbeatStore.discardPendingHeartbeats(event.pubkey)
        peerManager.handleRemovalByPeer(event.pubkey)
    }

    suspend fun processDeleteMyMessages(event: NostrEvent) {
        val peer = peerDao.getPeer(event.pubkey) ?: return
        if (isStalePeerCommand(event, peer)) return
        val payload = try {
            json.decodeFromString<DataDeletionPayload>(event.content)
        } catch (e: Exception) { return }
        // Same rule as PEER_REMOVED: the event key decides whose rows go; the payload only
        // has to agree with it when it names a key at all.
        if (payload.senderPubKeyHex.isNotEmpty() &&
            !payload.senderPubKeyHex.equals(event.pubkey, ignoreCase = true)) return
        peerManager.handleDeleteMyMessages(event.pubkey)
        // A notification still in the tray would go on quoting them.
        messageNotifier.refreshAll()
    }

    suspend fun processDeleteMyLocation(event: NostrEvent) {
        val peer = peerDao.getPeer(event.pubkey) ?: return
        if (isStalePeerCommand(event, peer)) return
        DeletedLocations.record(context, event.pubkey, minOf(event.createdAt * 1000L, System.currentTimeMillis()))
        heartbeatStore.discardPendingHeartbeats(event.pubkey)
        peerManager.handleDeleteMyLocation(event.pubkey)
    }

    suspend fun processTrackRequest(event: NostrEvent) {
        val payload = try {
            json.decodeFromString<TrackRequestPayload>(event.content)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode track request payload", e)
            return
        }

        // Bind the payload's claimed identity to the signing key, mirroring processTrackAccept.
        // The pending-request row, the review screen and the eventual accept are all keyed on
        // senderPublicKeyHex, so an unchecked mismatch would let the signer forge a request
        // "from" any other pubkey - and attach their own relay URL to that identity.
        if (payload.senderPublicKeyHex != event.pubkey) {
            Log.w(TAG, "Track request identity mismatch: signer=${event.pubkey}")
            return
        }

        // Bound the sender-controlled strings before they are persisted or shown. Without a
        // cap a stranger could store a near-1 MB "name" per request, inflating the table and
        // overflowing the 2 MB CursorWindow when the pending-requests list loads.
        val senderName = payload.senderDisplayName.take(MAX_PEER_DISPLAY_NAME_CHARS)
        // Only a URL the client can open is worth storing (the same rule an invite applies).
        // An http:// or over-long URL would become a contact that can never connect, with no
        // message; empty just means no direct relay, and replies still go out on every live one.
        val senderRelay = peerRelayUrlOrEmpty(payload.senderRelayUrl)

        Log.i(TAG, "Received track request from $senderName (${event.pubkey})")

        val existing = peerDao.getPeer(event.pubkey)

        // A receive-only relationship is not consent to send our location back.
        // All new sharing grants must go through the existing review/accept screen.
        // A stranger cannot bypass the flood cap by claiming a role change either.
        if (!shouldReviewTrackRequest(existing?.locationRole, payload.isRoleChange)) return

        // Flood cap: a stranger cycling keys sends signed-but-unsolicited new requests from
        // ever-changing pubkeys. Once the backlog is full, drop further NEW ones (a repeat
        // from an already-queued pubkey just REPLACEs its row, so it's exempt; role changes
        // come from existing contacts and are exempt too). The user clears the queue to
        // resume receiving new requests; the 30-day expiry drains it on its own.
        if (!payload.isRoleChange &&
            pendingRequestDao.getByPubkey(event.pubkey) == null &&
            pendingRequestDao.count() >= MAX_PENDING_TRACK_REQUESTS
        ) {
            Log.w(TAG, "Dropping track request from ${event.pubkey}: pending-request cap reached")
            return
        }

        val notifId = event.pubkey.hashCode() + NOTIF_ID_TRACK_REQUEST
        // Suppress relay retransmissions for new requests only - role changes are always shown
        if (!payload.isRoleChange &&
            notificationManager.activeNotifications.any { it.id == NOTIF_ID_TRACK_REQUEST && it.tag == event.pubkey }
        ) return

        val pendingRequest = PendingRequestEntity(
            senderPubkey = payload.senderPublicKeyHex,
            senderName = senderName,
            senderRelayUrl = senderRelay,
            isRoleChange = payload.isRoleChange,
            requestedRole = payload.requestedRole?.take(MAX_REQUESTED_ROLE_CHARS)
        )
        // The same request again, still in the tray: bring it up to date without another sound.
        val repeated = pendingRequestDao.getByPubkey(event.pubkey)?.let {
            it.isRoleChange == pendingRequest.isRoleChange && it.requestedRole == pendingRequest.requestedRole
        } == true
        pendingRequestDao.upsert(pendingRequest)
        val reviewIntent = Intent(context, com.locapeer.MainActivity::class.java).apply {
            setPackage(context.packageName)
            // Unique data URI: extras don't take part in PendingIntent matching
            // (Intent.filterEquals), and this request code (pubkey hash + NOTIF_ID_TRACK_REQUEST) is also the
            // one ProximityEngine used for the same contact, so the two notifications shared
            // one PendingIntent and FLAG_UPDATE_CURRENT made one open the other's screen.
            data = "locapeer-notif://track-request/${event.pubkey}".toUri()
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("navigateTo", "share-request")
            // The review screen loads the stored request by this key; nothing else is needed.
            putExtra(EXTRA_SENDER_PUBKEY, payload.senderPublicKeyHex)
            putExtra(com.locapeer.EXTRA_CANCEL_NOTIF_TAG, event.pubkey)
            putExtra(com.locapeer.EXTRA_CANCEL_NOTIF_ID, NOTIF_ID_TRACK_REQUEST)
            putExtra(com.locapeer.EXTRA_CANCEL_NOTIF_TOKEN, com.locapeer.util.NotificationCancelToken.get(context))
        }
        val declineIntent = Intent(context, TrackRequestReceiver::class.java).apply {
            setPackage(context.packageName)
            action = ACTION_TRACK_DECLINE
            data = "locapeer-notif://track-decline/${event.id}".toUri()
            putExtra(com.locapeer.invite.EXTRA_REQUEST_RECEIVED_AT, pendingRequest.receivedAt)
            putExtra(EXTRA_REQUESTED_ROLE, pendingRequest.requestedRole)
            putExtra(EXTRA_SENDER_PUBKEY, payload.senderPublicKeyHex)
            putExtra(EXTRA_SENDER_NAME, senderName)
            putExtra(EXTRA_SENDER_RELAY, senderRelay)
            putExtra(EXTRA_IS_ROLE_CHANGE, payload.isRoleChange)
        }
        val reviewPi = PendingIntent.getActivity(context, notifId, reviewIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val declinePi = PendingIntent.getBroadcast(context, notifId + 1, declineIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val senderLabel = senderName.take(40).ifBlank { context.getString(R.string.notif_someone) }
        val notifTitle = if (payload.isRoleChange) context.getString(R.string.notif_track_update_title, senderLabel)
                         else context.getString(R.string.notif_track_new_title, senderLabel)
        val requestedRoleLabel = when (payload.requestedRole) {
            PeerEntity.ROLE_SEND_RECEIVE -> context.getString(R.string.notif_role_send_receive)
            PeerEntity.ROLE_SEND -> context.getString(R.string.notif_role_send)
            PeerEntity.ROLE_RECEIVE -> context.getString(R.string.notif_role_receive)
            PeerEntity.ROLE_NONE -> context.getString(R.string.notif_role_none)
            else -> null
        }
        val notifBody = when {
            payload.isRoleChange && requestedRoleLabel != null ->
                context.getString(R.string.notif_track_requesting, senderLabel, requestedRoleLabel)
            payload.isRoleChange ->
                context.getString(R.string.notif_track_update_body, senderLabel)
            else ->
                context.getString(R.string.notif_track_new_body, senderLabel)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_message)
            .setContentTitle(notifTitle)
            .setContentText(notifBody)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(repeated)
            .setContentIntent(reviewPi)
            .addAction(0, context.getString(R.string.common_review), reviewPi)
            .addAction(0, context.getString(R.string.common_decline), declinePi)
            .build()
        notificationHistory.post(event.pubkey, NOTIF_ID_TRACK_REQUEST, notification, event.pubkey, remember = !repeated)
    }

    suspend fun processTrackAccept(event: NostrEvent) {
        val payload = try {
            json.decodeFromString<com.locapeer.invite.TrackAcceptPayload>(event.content)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode track accept payload", e)
            return
        }

        // Bind the payload's claimed identity to the signing key. The accept only ever
        // touches the signer's peer row, so a payload advertising a different pubkey is
        // either malformed or an attempt to redirect the relationship - reject it.
        if (!payload.acceptorPublicKeyHex.equals(event.pubkey, ignoreCase = true)) {
            Log.w(TAG, "Track accept identity mismatch: signer=${event.pubkey}")
            return
        }

        // A TRACK_ACCEPT is only meaningful as a reply to a request we sent, and every
        // outgoing request is preceded by a local peer row (scanning adds the peer
        // optimistically; role-change requests operate on an existing contact). With no
        // local record we never asked this key - ignoring the accept prevents a stranger
        // from unilaterally self-adding as a location recipient.
        val existingPeer = peerDao.getPeer(event.pubkey) ?: run {
            Log.w(TAG, "Ignoring unsolicited track accept from ${event.pubkey}")
            return
        }
        // Same replay guard as TRACK_DECLINE: an accept older than this contact row answers an
        // earlier request (before a remove and re-add), so it must not change the role or
        // raise the "accepted" notification again.
        if (isStalePeerCommand(event, existingPeer)) return

        Log.i(TAG, "Received track acceptance from ${event.pubkey}")
        val (before, after) = peerDao.applyTrackAccept(
            existingPeer.deviceId,
            // Keep the known relay when the payload's is not a usable wss:// URL; the relay client
            // would refuse it anyway, leaving the contact with no reachable relay on record.
            relayOf = { com.locapeer.invite.resolvedPeerRelayUrl(payload.acceptorRelayUrl, it.relayUrl) },
            // e.g. if they accepted RECEIVE (they receive from us), we become SEND (we send to them) -
            // but only if we were already sending; see roleAfterTrackAccept.
            roleOf = { roleAfterTrackAccept(it.locationRole, payload.acceptedRole) }
        ) ?: return
        val newLocationRole = after.locationRole
        relayClient.connect(after.relayUrl)
        // Only notify if this is a new connection or a role change - not on catch-up re-delivery.
        // Show the locally-stored contact name, not the payload's (remote-controlled) name, so a
        // peer can't spoof the name rendered in the system notification.
        val notifyName = existingPeer.displayName
            .ifBlank { payload.acceptorDisplayName.take(MAX_PEER_DISPLAY_NAME_CHARS) }
        if (before.locationRole != newLocationRole) {
            sendAcceptanceNotification(event.pubkey, notifyName)
        }
        Log.i(TAG, "$notifyName accepted your track request (LocationRole: $newLocationRole)")
    }

    suspend fun processTrackDecline(event: NostrEvent) {
        // Only act if we actually sent a request to this peer (peer exists optimistically)
        val peer = peerDao.getPeer(event.pubkey) ?: return
        val payload = try {
            json.decodeFromString<com.locapeer.invite.TrackDeclinePayload>(event.content)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode track decline payload", e)
            return
        }

        // Bind the payload's claimed identity to the signing key, exactly as the request and
        // accept handlers do: a signer must not be able to answer on another key's behalf.
        if (!payload.declinerPublicKeyHex.equals(event.pubkey, ignoreCase = true)) {
            Log.w(TAG, "Track decline identity mismatch: signer=${event.pubkey}")
            return
        }

        if (isStalePeerCommand(event, peer)) return
        Log.i(TAG, "Received track decline from ${event.pubkey}")
        // For new-request declines, remove the optimistically-added peer entry.
        // Role-change declines should leave the existing contact relationship intact.
        if (!payload.isRoleChange) {
            heartbeatStore.discardPendingHeartbeats(event.pubkey)
            peerManager.handleRemovalByPeer(event.pubkey)
        }
        // Prefer the locally stored name over the payload's remote-controlled one, as the
        // accept path does, so a peer can't choose the name shown in the notification.
        sendDeclineNotification(event.pubkey, peer.displayName.ifBlank {
            payload.declinerDisplayName.take(MAX_PEER_DISPLAY_NAME_CHARS)
        })
    }

    private fun sendAcceptanceNotification(pubkey: String, name: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            putExtra("navigateTo", "contacts")
        }
        val notifId = pubkey.hashCode() + NOTIF_ID_ACCEPT
        val pi = PendingIntent.getActivity(context, notifId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_message)
            .setContentTitle(context.getString(R.string.notif_contact_connected_title))
            .setContentText(context.getString(R.string.notif_contact_connected_text, name))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notificationHistory.post(pubkey, NOTIF_ID_ACCEPT, notification, pubkey)
    }

    private fun sendDeclineNotification(pubkey: String, name: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            putExtra("navigateTo", "contacts")
        }
        val notifId = pubkey.hashCode() + NOTIF_ID_DECLINE
        val pi = PendingIntent.getActivity(context, notifId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_message)
            .setContentTitle(context.getString(R.string.notif_request_declined_title))
            .setContentText(context.getString(R.string.notif_request_declined_text, name))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notificationHistory.post(pubkey, NOTIF_ID_DECLINE, notification, pubkey)
    }
}

package com.locapeer.subscriber

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.supervised.ACTION_SUPERVISED_INVITE_ACCEPT
import com.locapeer.supervised.ACTION_SUPERVISED_INVITE_DECLINE
import com.locapeer.supervised.ACTION_SUPERVISED_REGISTER_ACCEPT
import com.locapeer.supervised.ACTION_SUPERVISED_REGISTER_DECLINE
import com.locapeer.supervised.EXTRA_REGISTER_REQUESTED_AT
import com.locapeer.supervised.EXTRA_REQUESTER_NAME
import com.locapeer.supervised.EXTRA_REQUESTER_PUBKEY
import com.locapeer.supervised.EXTRA_REQUESTER_RELAY
import com.locapeer.supervised.SupervisedModeManager
import com.locapeer.supervised.SupervisedRegisterReceiver
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.supervised.ContactAddApprovalManager
import com.locapeer.supervised.ContactAddRequestPayload
import com.locapeer.supervised.ContactAddResponsePayload
import com.locapeer.supervised.SettingsChangeSummaryPayload
import com.locapeer.supervised.SupervisionResponseSender
import com.locapeer.supervised.SettingsChangeLines
import com.locapeer.supervised.mergeSettingsChangeLines
import com.locapeer.supervised.settingsChangeLine
import com.locapeer.supervised.SupervisedInvitePayload
import com.locapeer.supervised.SupervisedInviteReceiver
import com.locapeer.supervised.SupervisedInviteResponsePayload
import com.locapeer.supervised.SupervisedRegisterPayload
import com.locapeer.supervised.SupervisedRegisterResponsePayload
import com.locapeer.supervised.SupervisedSupervisorEndPayload
import com.locapeer.supervised.SupervisedDisableRequestPayload
import com.locapeer.supervised.SupervisedDisableResponsePayload
import com.locapeer.supervised.SupervisedWipePayload
import com.locapeer.supervised.UnlockRequestPayload
import com.locapeer.supervised.UnlockResponsePayload
import com.locapeer.nostr.NostrEvent
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SupervisionEvents"
// Clock-skew allowance when matching a supervisor's response to the request it answers.
private const val SUPERVISION_RESPONSE_SKEW_S = 3600L
// Cap on withdrawn supervision registrations remembered as already declined. Each one is a
// decline this device has published, so a relay replay cannot publish it a second time.
private const val MAX_ANSWERED_STRAY_ACCEPTS = 256
// Cap on a supervision request id. Real ids are UUIDs; this device echoes the id into every
// stored answer it keeps, so an over-long peer-chosen value must not reach that store.
private const val MAX_REQUEST_ID_CHARS = 64
// Minimum gap between "unknown device requested supervision" notices (all senders).
private const val UNKNOWN_REGISTER_NOTICE_INTERVAL_S = 3600L
private const val UNKNOWN_REGISTER_NOTIF_TAG = "supervised_register_unknown"
const val NOTIF_ID_SUPERVISED_REGISTER = 70000
const val NOTIF_ID_SUPERVISED_INVITE = 75000
private const val NOTIF_ID_SUPERVISED_CHANGE = 85000
/** Devices whose shown change lines are kept (supervised contacts are few). */
private const val MAX_SHOWN_SETTING_CHANGES = 16
private const val NOTIF_APPROVAL = 95001

/** Registration answers can only decide the pending request, within their freshness window. */
internal fun isCurrentSupervisionRegistrationResponse(
    pending: Boolean, requestedAt: Long, eventCreatedAt: Long, now: Long, accepted: Boolean
): Boolean = pending &&
    eventCreatedAt >= requestedAt - SUPERVISION_RESPONSE_SKEW_S &&
    eventCreatedAt >= now - (if (accepted) MAX_CATCHUP_SECONDS else SUPERVISION_EVENT_MAX_AGE_S) &&
    eventCreatedAt <= now + MAX_FUTURE_SKEW_S

/**
 * True when a notice that ends supervision was sent before the current one began ([startedAt], epoch
 * seconds): it ended an earlier supervision, and a late or repeated copy must not end this one.
 * Allows for the sender's clock running behind. Without a known start nothing is too old.
 */
internal fun endsEarlierSupervision(eventCreatedAt: Long, startedAt: Long): Boolean =
    startedAt > 0 && eventCreatedAt < startedAt - SUPERVISION_RESPONSE_SKEW_S

/**
 * True when a supervision accept from [senderPubkey] matches nothing on this device: it is not the
 * supervisor this device has requested (pending) or is under (active). A re-delivered accept from
 * the current supervisor is not stray; an accept for a request since withdrawn, or from someone
 * other than the current supervisor, is.
 */
internal fun isStraySupervisionAccept(
    supervisorPubkey: String, pending: Boolean, active: Boolean, senderPubkey: String
): Boolean = !(supervisorPubkey.isNotEmpty() && supervisorPubkey.equals(senderPubkey, ignoreCase = true) && (pending || active))

/**
 * An answer may only decide the request it names. The supervisor echoes the request time it
 * saw, so Accept/Decline tapped on a notification for an earlier attempt cannot decide a
 * newer one (the answer's own createdAt is the tap time, which always passes the timing
 * check). Answers from older supervisor builds carry no echo and are still accepted.
 */
internal fun doesRegisterAnswerMatchRequest(
    answerRequestCreatedAt: Long?, pendingRequestedAt: Long
): Boolean = answerRequestCreatedAt == null || answerRequestCreatedAt == pendingRequestedAt

/** Handles both sides of supervision: requests and answers, releases, approvals and change summaries. */
@Singleton
class SupervisionEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keyManager: KeyManager,
    private val peerDao: PeerDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val prefs: AppPreferences,
    private val notificationManager: NotificationManager,
    private val supervisedModeManager: SupervisedModeManager,
    private val supervisionApprovalManager: SupervisionApprovalManager,
    private val contactAddApprovalManager: ContactAddApprovalManager,
    private val supervisionResponseSender: SupervisionResponseSender,
    private val supervisionInviteResponder: com.locapeer.supervised.SupervisionInviteResponder,
    private val notificationHistory: com.locapeer.notifications.NotificationHistory
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Withdrawn registrations already declined, as "pubkey:requestedAt", oldest first. A relay
     *  replay of the same accept must not publish a second decline. Guarded by its own monitor. */
    private val answeredStrayRequests = java.util.LinkedHashSet<String>()

    /** Records [key] as declined. False when a decline for it has already gone out. */
    private fun tryMarkStrayRequestAnswered(key: String): Boolean =
        synchronized(answeredStrayRequests) {
            if (!answeredStrayRequests.add(key)) return@synchronized false
            while (answeredStrayRequests.size > MAX_ANSWERED_STRAY_ACCEPTS) {
                answeredStrayRequests.remove(answeredStrayRequests.first())
            }
            true
        }

    /** Last time the "unknown device requested supervision" notification was shown (epoch
     *  seconds). One global value rather than one per sender: strangers can cycle keys
     *  freely, so a per-pubkey map would grow without bound and post one notification per key. */
    private val unknownRegisterNotifiedAt = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * A notification action that only runs once the device is unlocked (Android 12+). Accepting
     * supervision starts sending this device's location to someone, or starts receiving theirs;
     * without this, anyone holding the locked phone could tap Accept from the lock screen
     * whenever the system shows full notification content there.
     */
    private fun lockScreenProtectedAction(title: String, intent: PendingIntent): NotificationCompat.Action =
        NotificationCompat.Action.Builder(0, title, intent)
            .setAuthenticationRequired(true)
            .build()

    // A notification opens the existing lock-gated approval UI. No decision or
    // contact information is exposed on the lock screen.
    fun updateApprovalNotification(request: SupervisionApprovalManager.PendingRequest?) {
        if (request == null) {
            notificationManager.cancel("approval", NOTIF_APPROVAL)
            return
        }
        val title = when (request.type) {
            SupervisionApprovalManager.RequestType.UNLOCK -> R.string.supervision_request_title
            SupervisionApprovalManager.RequestType.DISABLE -> R.string.supervision_disable_request_title
            SupervisionApprovalManager.RequestType.CONTACT_ADD -> R.string.contact_add_request_title
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val open = PendingIntent.getActivity(context, NOTIF_APPROVAL, intent, PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_location)
            .setContentTitle(context.getString(title))
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setTimeoutAfter(300_000L)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        notificationHistory.post("approval", NOTIF_APPROVAL, notification, request.fromPubkey)
    }

    suspend fun processUnlockRequest(event: NostrEvent) {
        // Ignore requests older than 5 minutes to avoid annoying the supervisor with stale popups
        if (outsideFreshnessWindow(event.createdAt, 300)) return

        peerDao.getPeer(event.pubkey) ?: return
        // Only show the approval dialog if this contact is explicitly marked as a supervised device;
        // any known contact can send a SUPERVISED_UNLOCK_REQUEST, so the isMySupervised flag prevents
        // social-engineering attacks from regular contacts.
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised != true) return
        val payload = try { json.decodeFromString<UnlockRequestPayload>(event.content) } catch (e: Exception) { return }
        if (payload.requestId.length > MAX_REQUEST_ID_CHARS) return
        supervisionApprovalManager.setPending(
            SupervisionApprovalManager.PendingRequest(
                fromPubkey = event.pubkey,
                // Peer-supplied name; bound so a multi-kilobyte "device name" can't render an
                // oversized approval dialog. Notifications only carry a localised title.
                deviceName = payload.deviceName.take(MAX_PEER_DISPLAY_NAME_CHARS),
                requestId = payload.requestId
            ),
            remainingMs = (event.createdAt + 300L) * 1000L - System.currentTimeMillis()
        )
    }

    suspend fun processUnlockResponse(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, 300)) return
        val settings = prefs.settings.first()
        if (settings.supervisorPubkey.isEmpty() ||
            !settings.supervisorPubkey.equals(event.pubkey, ignoreCase = true)) return
        val payload = try { json.decodeFromString<UnlockResponsePayload>(event.content) } catch (e: Exception) { return }
        supervisedModeManager.handleResponse(payload.requestId, payload.approved)
    }

    suspend fun processRegisterRequest(event: NostrEvent) {
        // Ignore requests older than 24 hours - supervisor must be reachable within a day
        if (outsideFreshnessWindow(event.createdAt, 86400)) return
        val peer = peerDao.getPeer(event.pubkey)
        if (peer == null) {
            notifyUnknownRegisterRequest(event)
            return
        }
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised == true) {
            // Already supervising this device: answer the (re)registration in-band with an
            // accept instead of another dialog. This closes the supervisor-initiated invite
            // loop (its 1062 accept step triggers this register request) and repairs the
            // handshake after our own process death without needing the supervisor again.
            // Echo the request time when the payload is readable, so the device can match the
            // answer to the request it names; an unreadable payload still gets an answer.
            val registerPayload = runCatching {
                json.decodeFromString<SupervisedRegisterPayload>(event.content)
            }.getOrNull()
            val requesterRelay = com.locapeer.supervised.registerAnswerRelay(
                registerPayload?.deviceRelayUrl.orEmpty(), peer.relayUrl
            )
            autoAcceptRegistration(peer, registerPayload?.requestedAt, requesterRelay)
            // The device accepted our invite (its register request is that acceptance).
            prefs.setSupervisionInviteAwaiting(event.pubkey, false)
            return
        }
        val payload = try {
            json.decodeFromString<SupervisedRegisterPayload>(event.content)
        } catch (e: Exception) { return }
        // Suppress relay retransmissions, and older requests delivered late, while the notification
        // is still active. A newer request replaces it: the device withdrew the one shown and asked
        // again, and it ignores an answer to a request it no longer waits for.
        val requestedAt = payload.requestedAt ?: 0L
        val shown = notificationManager.activeNotifications.firstOrNull {
            it.id == NOTIF_ID_SUPERVISED_REGISTER && it.tag == event.pubkey
        }
        if (shown != null && requestedAt <= shown.notification.extras.getLong(EXTRA_REGISTER_REQUESTED_AT)) return

        // Choose the relay before it goes into the action intents and, from there, into the stored
        // answer (SupervisionResponseSender), which dials it. Only a URL the client can open is
        // kept, and a request without one keeps the relay this contact is reached on, so the
        // answer is never lost to a dead URL - the same rule track requests use.
        val requesterRelay = com.locapeer.supervised.registerAnswerRelay(payload.deviceRelayUrl, peer.relayUrl)
        val notifId = event.pubkey.hashCode() + NOTIF_ID_SUPERVISED_REGISTER
        val acceptIntent = Intent(context, SupervisedRegisterReceiver::class.java).apply {
            setPackage(context.packageName)
            action = ACTION_SUPERVISED_REGISTER_ACCEPT
            // Unique data URI: extras don't take part in PendingIntent matching, so two peers
            // whose request codes collide must not overwrite each other's extras.
            data = "locapeer-notif://supervised-register-accept/${event.pubkey}".toUri()
            putExtra(EXTRA_REQUESTER_PUBKEY, event.pubkey)
            putExtra(EXTRA_REQUESTER_NAME, payload.deviceName.take(MAX_PEER_DISPLAY_NAME_CHARS))
            putExtra(EXTRA_REQUESTER_RELAY, requesterRelay)
            putExtra(EXTRA_REGISTER_REQUESTED_AT, requestedAt)
        }
        val declineIntent = Intent(context, SupervisedRegisterReceiver::class.java).apply {
            setPackage(context.packageName)
            action = ACTION_SUPERVISED_REGISTER_DECLINE
            data = "locapeer-notif://supervised-register-decline/${event.pubkey}".toUri()
            putExtra(EXTRA_REQUESTER_PUBKEY, event.pubkey)
            putExtra(EXTRA_REQUESTER_NAME, payload.deviceName.take(MAX_PEER_DISPLAY_NAME_CHARS))
            putExtra(EXTRA_REQUESTER_RELAY, requesterRelay)
            putExtra(EXTRA_REGISTER_REQUESTED_AT, requestedAt)
        }
        val acceptPi = PendingIntent.getBroadcast(
            context, notifId, acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declinePi = PendingIntent.getBroadcast(
            context, notifId + 1, declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data = "locapeer-notif://supervised-register/${event.pubkey}".toUri()
            putExtra("navigateTo", "contacts")
            putExtra(com.locapeer.EXTRA_CANCEL_NOTIF_TAG, event.pubkey)
            putExtra(com.locapeer.EXTRA_CANCEL_NOTIF_ID, NOTIF_ID_SUPERVISED_REGISTER)
            putExtra(com.locapeer.EXTRA_CANCEL_NOTIF_TOKEN, com.locapeer.util.NotificationCancelToken.get(context))
        }
        val openAppPi = PendingIntent.getActivity(
            context, notifId + 2, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_alert)
            .setContentTitle(context.getString(R.string.notif_supervisor_request_title, payload.deviceName.take(MAX_PEER_DISPLAY_NAME_CHARS)))
            .setContentText(context.getString(R.string.notif_supervisor_request_text))
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText(context.getString(R.string.notif_supervisor_request_big, payload.deviceName.take(MAX_PEER_DISPLAY_NAME_CHARS))))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppPi)
            .addAction(lockScreenProtectedAction(context.getString(R.string.notif_action_accept), acceptPi))
            .addAction(0, context.getString(R.string.common_decline), declinePi)
            .setAutoCancel(false)
            // Replacing the one shown is no new alert: the same contact still wants the same thing.
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply { putLong(EXTRA_REGISTER_REQUESTED_AT, requestedAt) })
            // Who is asking is hidden on a locked screen, like the other contact alerts.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        notificationHistory.post(
            event.pubkey, NOTIF_ID_SUPERVISED_REGISTER, notification, event.pubkey, remember = shown == null
        )
    }

    /**
     * A device we have not added as a contact asked us to supervise it. A silent drop would
     * leave that device waiting forever, so show one low-priority notice telling the user to
     * add it as a contact first. The request goes no further until they do.
     *
     * The event must decrypt to a valid register payload, so random kind-1055 noise is not
     * shown. Throttled globally to one notice per [UNKNOWN_REGISTER_NOTICE_INTERVAL_S] under
     * one fixed tag, so a stranger cycling keys can neither flood the shade nor grow memory.
     */
    private suspend fun notifyUnknownRegisterRequest(event: NostrEvent) {
        try {
            val _ = json.decodeFromString<SupervisedRegisterPayload>(event.content)
        } catch (e: Exception) { return }
        val nowS = Instant.now().epochSecond
        val last = unknownRegisterNotifiedAt.get()
        if (nowS - last < UNKNOWN_REGISTER_NOTICE_INTERVAL_S) return
        if (!unknownRegisterNotifiedAt.compareAndSet(last, nowS)) return
        notificationHistory.post(
            UNKNOWN_REGISTER_NOTIF_TAG,
            NOTIF_ID_SUPERVISED_REGISTER,
            NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.notif_supervisor_unknown_request_title))
                .setContentText(context.getString(R.string.notif_supervisor_unknown_request_text))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)
                .build()
        )
    }

    suspend fun processRegisterResponse(event: NostrEvent, accepted: Boolean) {
        val settings = prefs.settings.first()
        // The supervisor's key isn't known: a wanted answer would be taken for a stray one.
        if (settings.unreadable) return
        if (accepted && isStraySupervisionAccept(
                settings.supervisorPubkey, settings.supervisionPending, settings.supervisionActive, event.pubkey
            )
        ) {
            releaseStraySupervisionAccept(event)
            return
        }
        if (settings.supervisorPubkey.isEmpty() ||
            !settings.supervisorPubkey.equals(event.pubkey, ignoreCase = true)) return
        if (!isCurrentSupervisionRegistrationResponse(
                settings.supervisionPending, settings.supervisionRequestedAt,
                event.createdAt, Instant.now().epochSecond, accepted
            )
        ) return
        val payload = try {
            json.decodeFromString<SupervisedRegisterResponsePayload>(event.content)
        } catch (e: Exception) { return }
        val (_, pubHex) = keyManager.ensureKeypair()
        if (payload.devicePubkeyHex != pubHex) return
        // An answer that contradicts itself is neither.
        if (payload.accepted != accepted) return
        if (!doesRegisterAnswerMatchRequest(payload.requestCreatedAt, settings.supervisionRequestedAt)) return
        // Other responses or local cancellation can race decryption. Decide and update the
        // same pending request atomically before notifying the user or resetting state.
        if (!prefs.applySupervisionRegistrationResponse(
                settings.supervisorPubkey, settings.supervisionRequestedAt, accepted
            )
        ) return

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigateTo", "settings")
        }
        val pi = PendingIntent.getActivity(
            context, "supervised_register_response".hashCode(), openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (accepted) {
            val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.notif_supervised_active_title))
                .setContentText(context.getString(R.string.notif_supervised_active_text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            notificationHistory.post("supervised_register", NOTIF_ID_SUPERVISED_REGISTER, notification, event.pubkey)
        } else {
            supervisedModeManager.reset()
            val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.notif_supervised_declined_title))
                .setContentText(context.getString(R.string.notif_supervised_declined_text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            notificationHistory.post("supervised_register", NOTIF_ID_SUPERVISED_REGISTER, notification, event.pubkey)
        }
    }

    /**
     * A contact accepted a supervision request this device no longer has: it was withdrawn
     * before they answered, or this device has since moved to another supervisor. Their app
     * now treats the device as supervised (forced missed-update alerts, approval dialogs) while
     * this side is not. Decline it in-band (kind 1062, accepted=false), which releases that
     * claim on their side. A fresh accept must name this device and match a withdrawn
     * registration. The record also authorizes cleanup after the supervisor contact is deleted.
     */
    private suspend fun releaseStraySupervisionAccept(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, SUPERVISION_EVENT_MAX_AGE_S)) return
        val payload = try {
            json.decodeFromString<SupervisedRegisterResponsePayload>(
                event.content
            )
        } catch (e: Exception) { return }
        if (payload.devicePubkeyHex != keyManager.ensureKeypair().second) return
        // The accept must answer a registration this device withdrew. A contact cannot invent
        // one, so the reply is tied to a request this device really made.
        val withdrawn = prefs.matchingWithdrawnSupervisionRequest(event.pubkey, payload.requestCreatedAt)
            ?: return
        // Key the decline to the matched registration so a replay cannot answer it twice.
        val key = "${withdrawn.supervisorPubkey}:${withdrawn.requestedAt}"
        if (!tryMarkStrayRequestAnswered(key)) return
        Log.i(TAG, "Declining a supervision accept from ${event.pubkey} for a withdrawn request")
        supervisionInviteResponder.respond(event.pubkey, accepted = false)
        prefs.removeWithdrawnSupervisionRequest(withdrawn.supervisorPubkey, withdrawn.requestedAt)
    }

    // ── Supervised-mode state changes (kinds 1061-1066) ─────────────────────────────

    /** Answer a supervised registration we already agreed to (isMySupervised): promote
     *  received location capability + missed-heartbeat alerts and reply in-band. Closes
     *  the supervisor-initiated invite loop (its 1062 accept step triggers the 1055
     *  register request that lands here) and re-answers after our process death.
     *
     *  Goes through [SupervisionResponseSender] so the answer is on disk before it is
     *  published: this path answers without the user tapping anything, so a registration
     *  that arrives while the relay is down would otherwise be lost until the device asked
     *  again. */
    private suspend fun autoAcceptRegistration(peer: PeerEntity, requestedAt: Long?, requesterRelay: String) {
        supervisionResponseSender.accept(peer.deviceId, requesterRelay, requestCreatedAt = requestedAt)
        Log.d(TAG, "Auto-answered supervised registration from ${peer.deviceId}")
    }

    /** Device side (kind 1061): a supervisor has asked to supervise this device. */
    suspend fun processSupervisedInvite(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, SUPERVISION_EVENT_MAX_AGE_S)) return
        // Only a peer this device already knows can ask; invites from strangers are
        // dropped (registration as a stranger was never surfaced either).
        peerDao.getPeer(event.pubkey) ?: return
        // Supervision is one-to-one and cannot be changed while active or pending. While the
        // settings can't be read the invite is still shown rather than lost: accepting it checks
        // the stored file again (see SupervisedInviteReceiver).
        if (prefs.settings.first().supervisedModeEnabled) return
        // Suppress relay retransmissions while the invite notification is still active.
        if (notificationManager.activeNotifications.any {
                it.id == NOTIF_ID_SUPERVISED_INVITE && it.tag == event.pubkey }) return
        val payload = try {
            json.decodeFromString<SupervisedInvitePayload>(event.content)
        } catch (e: Exception) { return }
        val supervisorName = payload.supervisorName.take(MAX_PEER_DISPLAY_NAME_CHARS)
        val acceptIntent = Intent(context, SupervisedInviteReceiver::class.java).apply {
            setPackage(context.packageName)
            action = ACTION_SUPERVISED_INVITE_ACCEPT
            // Unique data URI: extras don't take part in PendingIntent matching, so two peers
            // whose request codes collide must not overwrite each other's extras.
            data = "locapeer-notif://supervised-invite-accept/${event.pubkey}".toUri()
            putExtra(EXTRA_REQUESTER_PUBKEY, event.pubkey)
            putExtra(EXTRA_REQUESTER_NAME, supervisorName)
        }
        val declineIntent = Intent(context, SupervisedInviteReceiver::class.java).apply {
            setPackage(context.packageName)
            action = ACTION_SUPERVISED_INVITE_DECLINE
            data = "locapeer-notif://supervised-invite-decline/${event.pubkey}".toUri()
            putExtra(EXTRA_REQUESTER_PUBKEY, event.pubkey)
            putExtra(EXTRA_REQUESTER_NAME, supervisorName)
        }
        val baseId = event.pubkey.hashCode() + NOTIF_ID_SUPERVISED_INVITE
        val acceptPi = PendingIntent.getBroadcast(
            context, baseId, acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declinePi = PendingIntent.getBroadcast(
            context, baseId + 1, declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        notificationHistory.post(
            event.pubkey,
            NOTIF_ID_SUPERVISED_INVITE,
            NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.notif_supervised_invite_title, supervisorName))
                .setContentText(context.getString(R.string.notif_supervised_invite_text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(false)
                .addAction(lockScreenProtectedAction(context.getString(R.string.notif_action_accept), acceptPi))
                .addAction(0, context.getString(R.string.common_decline), declinePi)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build(),
            contactId = event.pubkey
        )
    }

    /** Supervisor side (kind 1062): answer to an invite we sent. */
    suspend fun processSupervisedInviteResponse(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, SUPERVISION_EVENT_MAX_AGE_S)) return
        // Invite answers only exist in our supervisor role, which the check below establishes. We
        // may be supervised ourselves at the same time, so our own supervisor says nothing here.
        peerDao.getPeer(event.pubkey) ?: return
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised != true) return
        val payload = try {
            json.decodeFromString<SupervisedInviteResponsePayload>(event.content)
        } catch (e: Exception) { return }
        if (!payload.devicePubkeyHex.equals(event.pubkey, ignoreCase = true)) return
        // Acceptance arrives through the 1055/1056 register handshake (auto-answered
        // above); a decline is the real state change here and releases the claim the
        // "Supervise" toggle made when it sent the invite.
        if (!payload.accepted) {
            if (endsEarlierSupervision(event.createdAt, prefs.supervisionStartedAt(event.pubkey))) return
            sharingConfigDao.clearSupervision(event.pubkey)
            prefs.setSupervisionInviteAwaiting(event.pubkey, false)
            Log.i(TAG, "Supervision invite declined by ${event.pubkey}")
        }
    }

    /** Device side (kind 1063): the supervisor released supervision without deleting us. */
    suspend fun processSupervisedSupervisorEnd(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, SUPERVISION_EVENT_MAX_AGE_S)) return
        val settings = prefs.settings.first()
        if (settings.supervisorPubkey.isEmpty()) return
        if (!settings.supervisorPubkey.equals(event.pubkey, ignoreCase = true)) return
        if (endsEarlierSupervision(event.createdAt, settings.supervisionRequestedAt)) return
        val payload = try {
            json.decodeFromString<SupervisedSupervisorEndPayload>(event.content)
        } catch (e: Exception) { return }
        if (!payload.supervisorPubkeyHex.equals(event.pubkey, ignoreCase = true)) return
        // The other side decided; clear whatever state we had (pending or active) and
        // tell the user explicitly instead of leaving them to discover it in Settings.
        prefs.clearSupervisedMode()
        supervisedModeManager.reset()
        Log.i(TAG, "Supervised mode ended by the supervisor")
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, "supervised_ended".hashCode(), openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        notificationHistory.post(
            "supervised_ended",
            NOTIF_ID_SUPERVISED_REGISTER,
            NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.notif_supervision_ended_title))
                .setContentText(context.getString(R.string.notif_supervision_ended_text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
            contactId = event.pubkey
        )
    }

    /** Supervisor side (kind 1064): the supervised device asked to release supervision. */
    suspend fun processSupervisedDisableRequest(event: NostrEvent) {
        // Same gating as unlock requests: fresh, known contact, explicitly supervised;
        // any other peer can send the kind but it never reaches the dialog.
        if (outsideFreshnessWindow(event.createdAt, 300)) return
        peerDao.getPeer(event.pubkey) ?: return
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised != true) return
        val payload = try {
            json.decodeFromString<SupervisedDisableRequestPayload>(event.content)
        } catch (e: Exception) { return }
        if (payload.requestId.length > MAX_REQUEST_ID_CHARS) return
        supervisionApprovalManager.setPending(
            SupervisionApprovalManager.PendingRequest(
                fromPubkey = event.pubkey,
                deviceName = payload.deviceName.take(MAX_PEER_DISPLAY_NAME_CHARS),
                requestId = payload.requestId,
                type = SupervisionApprovalManager.RequestType.DISABLE
            ),
            remainingMs = (event.createdAt + 300L) * 1000L - System.currentTimeMillis()
        )
    }

    /** Device side (kind 1065): the supervisor answered our disable request. */
    suspend fun processSupervisedDisableResponse(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, 300)) return
        val settings = prefs.settings.first()
        if (settings.supervisorPubkey.isEmpty() ||
            !settings.supervisorPubkey.equals(event.pubkey, ignoreCase = true)) return
        val payload = try {
            json.decodeFromString<SupervisedDisableResponsePayload>(event.content)
        } catch (e: Exception) { return }
        supervisedModeManager.handleDisableResponse(payload.requestId, payload.approved)
    }

    /** Supervisor side (kind 1066): this supervised device erased its own identity. */
    suspend fun processSupervisedWipeNotice(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, SUPERVISION_EVENT_MAX_AGE_S)) return
        peerDao.getPeer(event.pubkey) ?: return
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised != true) return
        val payload = try {
            json.decodeFromString<SupervisedWipePayload>(event.content)
        } catch (e: Exception) { return }
        if (!payload.devicePubkeyHex.equals(event.pubkey, ignoreCase = true)) return
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, "supervised_wipe".hashCode(), openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        notificationHistory.post(
            "supervised_wipe:${event.pubkey}",
            NOTIF_ID_SUPERVISED_REGISTER,
            NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.notif_supervised_wipe_title))
                .setContentText(context.getString(R.string.notif_supervised_wipe_text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
            contactId = event.pubkey
        )
    }

    /** Supervisor side (kind 1067): the supervised device asked to add a new sharing
     *  destination. Same gating as unlock/disable requests - the requester must be an
     *  explicitly supervised contact; the dialog shows the PROPOSED CONTACT's name. */
    suspend fun processContactAddRequest(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, 300)) return
        peerDao.getPeer(event.pubkey) ?: return
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised != true) return
        val payload = try {
            json.decodeFromString<ContactAddRequestPayload>(event.content)
        } catch (e: Exception) { return }
        if (payload.requestId.length > MAX_REQUEST_ID_CHARS) return
        supervisionApprovalManager.setPending(
            SupervisionApprovalManager.PendingRequest(
                fromPubkey = event.pubkey,
                // The dialog "deviceName" slot carries the proposed contact's bound name.
                deviceName = payload.contactName.take(MAX_PEER_DISPLAY_NAME_CHARS),
                requestId = payload.requestId,
                type = SupervisionApprovalManager.RequestType.CONTACT_ADD
            ),
            remainingMs = (event.createdAt + 300L) * 1000L - System.currentTimeMillis()
        )
    }

    /** Child side (kind 1068): the supervisor answered our contact-add request. */
    suspend fun processContactAddResponse(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, 300)) return
        val settings = prefs.settings.first()
        if (settings.supervisorPubkey.isEmpty() ||
            !settings.supervisorPubkey.equals(event.pubkey, ignoreCase = true)) return
        val payload = try {
            json.decodeFromString<ContactAddResponsePayload>(event.content)
        } catch (e: Exception) { return }
        contactAddApprovalManager.handleResponse(payload.requestId, payload.approved)
    }

    /** Lines this device's current settings-change notification already shows, and when it was
     *  last appended to. A burst arrives as several summaries and each one replaces the
     *  notification, so without this only the last summary (the last few changes) stayed
     *  visible. Guarded by [shownSettingChangesLock]; bounded in both directions. */
    private val shownSettingChanges = java.util.LinkedHashMap<String, SettingsChangeLines>()

    private val shownSettingChangesLock = Any()

    /** The notification text for a new summary: what is already shown plus [arriving]. */
    private fun mergedSettingsChangeLines(devicePubkey: String, arriving: List<String>): String =
        synchronized(shownSettingChangesLock) {
            val previous = shownSettingChanges.remove(devicePubkey)
            val merged = mergeSettingsChangeLines(previous, arriving, android.os.SystemClock.elapsedRealtime())
            // Reinsert last so eviction drops the least recently updated device.
            shownSettingChanges[devicePubkey] = merged
            while (shownSettingChanges.size > MAX_SHOWN_SETTING_CHANGES) {
                shownSettingChanges.remove(shownSettingChanges.keys.first())
            }
            merged.notificationText(com.locapeer.util.AppLocale.locale())
        }

    /** Supervisor side (kind 1069): batched summary of settings changes the supervised
     *  device made while under an approved unlock, rendered as one notification. */
    suspend fun processSettingsChangeSummary(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, 300)) return
        peerDao.getPeer(event.pubkey) ?: return
        if (sharingConfigDao.getForPeer(event.pubkey)?.isMySupervised != true) return
        val payload = try {
            json.decodeFromString<SettingsChangeSummaryPayload>(event.content)
        } catch (e: Exception) { return }
        if (payload.entries.isEmpty()) return
        val arriving = payload.entries.take(8).map { entry ->
            // Peer-supplied text rendered in a notification: bound it like other peer names.
            settingsChangeLine(context, entry.area, entry.peerName?.take(MAX_PEER_DISPLAY_NAME_CHARS))
        }
        // A burst arrives as several summaries and each one replaces this notification, so the
        // lines already shown are merged in instead of being overwritten by the latest alone.
        val lines = mergedSettingsChangeLines(event.pubkey, arriving)
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, "supervised_changes".hashCode(), openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        notificationHistory.post(
            event.pubkey,
            NOTIF_ID_SUPERVISED_CHANGE,
            NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_alert)
                .setContentTitle(context.getString(R.string.change_notif_title))
                .setContentText(lines)
                .setStyle(NotificationCompat.BigTextStyle().bigText(lines))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
            contactId = event.pubkey,
            // Only the new lines: the earlier ones are already in the history.
            text = arriving.distinct().joinToString("\n")
        )
    }
}

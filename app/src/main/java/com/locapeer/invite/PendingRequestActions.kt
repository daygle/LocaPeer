package com.locapeer.invite

import android.app.NotificationManager
import android.util.Log
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.entity.PendingRequestEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.subscriber.NOTIF_ID_TRACK_REQUEST
import com.locapeer.supervised.ContactAddApprovalManager
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PendingRequestActions"

/**
 * Accepts or declines a stored incoming track request. Shared by the request review screen and
 * the pending-requests list so both apply the same contact update and response; the notification
 * decline action goes through [TrackRequestReceiver], which only ever declines.
 */
@Singleton
class PendingRequestActions @Inject constructor(
    private val pendingRequestDao: PendingRequestDao,
    private val trackResponseSender: TrackResponseSender,
    private val notificationManager: NotificationManager,
    private val prefs: AppPreferences,
    private val contactAddApprovalManager: ContactAddApprovalManager,
    private val executor: ContactAddExecutor,
) {
    /**
     * Adds (or updates) the requester as a contact with [locationRole], answers with a
     * TRACK_ACCEPT and clears the request.
     *
     * While supervised, accepting an inbound track request establishes a NEW sharing
     * destination, so it goes through the supervisor's per-action approval queue (kind
     * 1067/1068): the queued intent is durable, and the actual accept is executed by
     * [ContactAddExecutor] once the supervisor answers (or straight away when unsupervised).
     */
    suspend fun accept(
        request: PendingRequestEntity,
        locationRole: String,
        messagingEnabled: Boolean,
        onResult: (ContactAddApprovalManager.AddResult) -> Unit = {},
    ) {
        if (prefs.settings.first().supervisionActive) {
            contactAddApprovalManager.requestAdd(
                contactPubkeyHex = request.senderPubkey,
                contactName = request.senderName,
                action = ContactAddApprovalManager.AddAction.InboundAccept(
                    request = request,
                    locationRole = locationRole,
                    messagingEnabled = messagingEnabled
                ),
                onDecided = onResult,
            )
            return
        }
        // Supervision may have ended between the caller's check and this one: report the
        // immediate outcome so a caller already in its waiting state is not left there.
        val completed = executor.completeInboundAccept(request, locationRole, messagingEnabled)
        onResult(
            if (completed) ContactAddApprovalManager.AddResult.COMPLETED
            else ContactAddApprovalManager.AddResult.FAILED
        )
    }

    /**
     * Withdraws an accept still waiting for the supervisor's approval. The stored request is
     * left in place, so it can still be accepted again or declined. An accept the supervisor
     * already approved and that is now completing is not stopped.
     */
    suspend fun cancelAccept(senderPubkey: String) {
        contactAddApprovalManager.cancelPending(senderPubkey)
    }

    /** Answers with a TRACK_DECLINE and clears the request. */
    suspend fun decline(request: PendingRequestEntity) {
        // Consume the request FIRST, with the same compare-and-delete the accept transaction
        // uses: whichever of accept and decline removes the row is the only one that answers.
        // Recording the decline first would let an accept land in between and send the
        // requester both answers. The cost is a narrow window where a process death after this
        // delete loses the decline; the requester's request then simply goes unanswered.
        if (pendingRequestDao.deleteIfUnchanged(request) == 0) return
        notificationManager.cancel(request.senderPubkey, NOTIF_ID_TRACK_REQUEST)
        try {
            // Recorded before publishing and replayed until it is handed to the relay client.
            trackResponseSender.sendDecline(request.senderPubkey, request.senderRelayUrl, request.isRoleChange)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record track decline", e)
        }
    }
}

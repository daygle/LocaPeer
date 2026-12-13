package com.locapeer.supervised

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.locapeer.R
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val ACTION_SUPERVISED_REGISTER_ACCEPT = "com.locapeer.SUPERVISED_REGISTER_ACCEPT"
const val ACTION_SUPERVISED_REGISTER_DECLINE = "com.locapeer.SUPERVISED_REGISTER_DECLINE"
const val EXTRA_REQUESTER_PUBKEY = "requester_pubkey"
const val EXTRA_REQUESTER_NAME = "requester_name"
const val EXTRA_REQUESTER_RELAY = "requester_relay"
/** The request's own creation time (epoch seconds), echoed in the answer. */
const val EXTRA_REGISTER_REQUESTED_AT = "register_requested_at"

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SupervisedRegisterReceiverEntryPoint {
    /** Owns the durable record, the supervisor-side configuration and the answer's publish. */
    fun supervisionResponseSender(): SupervisionResponseSender
}

class SupervisedRegisterReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // The framework's receiver context ignores AppCompat's per-app locale on Android
        // 8-12; the toasts below are user-visible, so resolve them in the app language.
        val localized = com.locapeer.util.AppLocale.wrap(context)
        val requesterPubkey = intent.getStringExtra(EXTRA_REQUESTER_PUBKEY) ?: return

        // Clear the approval notification before any further early return: a malformed action
        // would otherwise leave a notification that can no longer be answered.
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(
            requesterPubkey,
            com.locapeer.subscriber.NOTIF_ID_SUPERVISED_REGISTER
        )

        val requesterName = intent.getStringExtra(EXTRA_REQUESTER_NAME) ?: return
        val requesterRelay = intent.getStringExtra(EXTRA_REQUESTER_RELAY) ?: ""
        val requestedAt = intent.getLongExtra(EXTRA_REGISTER_REQUESTED_AT, 0L).takeIf { it > 0 }

        val ep = EntryPointAccessors
            .fromApplication(context.applicationContext, SupervisedRegisterReceiverEntryPoint::class.java)

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    ACTION_SUPERVISED_REGISTER_ACCEPT -> {
                        Log.d("SupervisedRegisterReceiver", "Accepted supervised registration from $requesterName")
                        // Records the answer BEFORE the supervisor writes its own flags
                        // (forced missed-heartbeat alerts, receive-capable role), then
                        // configures, then publishes. A crash at any step leaves a record the
                        // next start finishes, so the device is never told about a supervision
                        // the supervisor did not commit to, and the answer is never lost.
                        // Confirm local setup only after handoff to the relay client.
                        // A failed configuration or publish keeps the answer queued for a retry.
                        val accepted = ep.supervisionResponseSender()
                            .accept(requesterPubkey, requesterRelay, requestedAt)
                        if (accepted) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(localized, localized.getString(R.string.toast_now_supervising, requesterName), Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Log.w("SupervisedRegisterReceiver", "Accept for $requesterName queued for a later retry")
                        }
                    }
                    ACTION_SUPERVISED_REGISTER_DECLINE -> {
                        Log.d("SupervisedRegisterReceiver", "Declined supervised registration from $requesterName")
                        val declined = ep.supervisionResponseSender()
                            .decline(requesterPubkey, requesterRelay, requestedAt)
                        if (declined) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(localized, localized.getString(R.string.toast_declined_supervision, requesterName), Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Log.w("SupervisedRegisterReceiver", "Decline for $requesterName queued for a later retry")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("SupervisedRegisterReceiver", "Error handling supervised registration action", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

}

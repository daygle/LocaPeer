package com.locapeer.supervised

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.locapeer.R
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.util.launchForBroadcast
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val ACTION_SUPERVISED_INVITE_ACCEPT = "com.locapeer.SUPERVISED_INVITE_ACCEPT"
const val ACTION_SUPERVISED_INVITE_DECLINE = "com.locapeer.SUPERVISED_INVITE_DECLINE"

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SupervisedInviteReceiverEntryPoint {
    fun prefs(): AppPreferences
    fun supervisedModeManager(): SupervisedModeManager
    fun peerDao(): PeerDao
    fun supervisionInviteResponder(): SupervisionInviteResponder
}

/**
 * Notification actions for SUPERVISED_INVITE (kind 1061): a supervisor has asked to
 * supervise this device. Acceptance mirrors enableSupervisedMode (pending state +
 * role promotion + register request, which the supervisor auto-answers because it
 * already flagged the device); declining tells the supervisor in-band (kind 1062)
 * so its "Supervise" switch doesn't sit in a pending state forever.
 *
 * Answers to the invite go through [SupervisionInviteResponder], which records the
 * decision before publishing and retries it on reconnect and at the next start - a
 * receiver has no lifetime to retry in, and a lost decline left the supervisor's flow
 * waiting on a reply that never came.
 */
class SupervisedInviteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // The framework's receiver context ignores AppCompat's per-app locale on Android
        // 8-12; the toasts below are user-visible, so resolve them in the app language.
        val localized = com.locapeer.util.AppLocale.wrap(context)
        val supervisorPubkey = intent.getStringExtra(EXTRA_REQUESTER_PUBKEY) ?: return
        // Fall back to the key prefix, as every other peer name path does, rather than to a
        // hard-coded English label that would show untranslated in 50 other languages.
        val supervisorName = intent.getStringExtra(EXTRA_REQUESTER_NAME)
            ?: supervisorPubkey.take(8)

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.cancel(
            supervisorPubkey,
            com.locapeer.subscriber.NOTIF_ID_SUPERVISED_INVITE
        )

        val ep = EntryPointAccessors
            .fromApplication(context.applicationContext, SupervisedInviteReceiverEntryPoint::class.java)

        launchForBroadcast(TAG) {
            when (intent.action) {
                ACTION_SUPERVISED_INVITE_ACCEPT -> {
                    Log.d(TAG, "Accepted supervision invite from $supervisorName")
                    // Refuse if this device is already supervised or has a pending request:
                    // supervision is one-to-one, and accepting a second supervisor would
                    // silently orphan the first relationship.
                    // One accept at a time, so that two together can't both pass this check.
                    val alreadySupervised = acceptMutex.withLock {
                        val supervised = ep.prefs().settings.first().supervisedModeEnabled
                        if (!supervised) ep.prefs().setSupervisedMode(enabled = true, supervisorPubkey = supervisorPubkey)
                        supervised
                    }
                    if (alreadySupervised) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(localized, localized.getString(R.string.toast_already_supervised), Toast.LENGTH_SHORT).show()
                        }
                        ep.supervisionInviteResponder().respond(supervisorPubkey, accepted = false)
                        return@launchForBroadcast
                    }
                    // Supervision only works if the supervisor receives this device's
                    // location: promote the SEND role on their contact row (mirrors
                    // SettingsViewModel.enableSupervisedMode).
                    val supervisor = ep.peerDao().getPeer(supervisorPubkey)
                    if (supervisor != null) {
                        val promotedRole = PeerEntity.roleWithSend(supervisor.locationRole)
                        if (promotedRole != supervisor.locationRole) {
                            ep.peerDao().upsertPeer(supervisor.copy(locationRole = promotedRole))
                        }
                    }
                    // The supervisor has already flagged this device, so its register
                    // handler auto-answers with an accept - no extra notification there.
                    ep.supervisedModeManager().sendRegisterRequest(supervisorPubkey)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(localized, localized.getString(R.string.toast_now_supervised, supervisorName), Toast.LENGTH_SHORT).show()
                    }
                }
                ACTION_SUPERVISED_INVITE_DECLINE -> {
                    Log.d(TAG, "Declined supervision invite from $supervisorName")
                    ep.supervisionInviteResponder().respond(supervisorPubkey, accepted = false)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(localized, localized.getString(R.string.toast_declined_supervision_invite, supervisorName), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "SupervisedInviteReceiver"
        val acceptMutex = Mutex()
    }
}

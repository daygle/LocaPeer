package com.locapeer.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.locapeer.EXTRA_CANCEL_NOTIF_ID
import com.locapeer.EXTRA_CANCEL_NOTIF_TAG
import com.locapeer.EXTRA_CANCEL_NOTIF_TOKEN
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.subscriber.TrackingAlertPayload
import com.locapeer.util.AppNotifications
import com.locapeer.util.NotificationCancelToken
import com.locapeer.util.QuietHours
import com.locapeer.util.backgroundScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ContactAlerts"

/** Whether the user's alert switch or quiet hours (Settings -> Privacy) hold alerts back right now. */
internal fun AppSettings.alertsSilencedNow(): Boolean =
    !alertNotificationsEnabled || QuietHours.isQuietNow(quietHoursEnabled, quietStartMinute, quietEndMinute)

/** What the geofence and proximity engines do once they decide that a contact's position is worth an alert. */
@Singleton
class ContactAlerts @Inject constructor(
    @ApplicationContext private val context: Context,
    private val relayClient: NostrRelayClient,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val prefs: AppPreferences,
    private val notificationHistory: NotificationHistory
) {
    private val scope = backgroundScope(TAG)

    /**
     * Shows an alert about a contact: a tap opens the map on them, the action opens their chat.
     * [source] says what raised it ("proximity", "geofence/<area id>"). [stillWanted] is asked last,
     * so an alert about a contact removed meanwhile is dropped.
     */
    suspend fun show(
        source: String,
        tag: String,
        id: Int,
        @DrawableRes icon: Int,
        title: String,
        text: String,
        personDeviceId: String,
        personName: String,
        stillWanted: suspend () -> Boolean = { true }
    ) {
        // Only the notification is held back: the peer-side TRACKING_ALERT still sends, and the
        // engines have already recorded the crossing in their own state.
        if (prefs.settings.first().alertsSilencedNow()) return

        // A unique data URI keys each PendingIntent to its source and person. The request code
        // alone can't: extras don't take part in PendingIntent matching (Intent.filterEquals), so
        // two keys whose hashCode collides would share one PendingIntent, and FLAG_UPDATE_CURRENT
        // would overwrite the other's extras, routing its tap to the wrong contact.
        fun open(screen: String, extras: Intent.() -> Unit): PendingIntent {
            val uri = "locapeer-notif://$source/$personDeviceId/$screen"
            val intent = Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = uri.toUri()
                putExtra("navigateTo", screen)
                extras()
            }
            return PendingIntent.getActivity(
                context, uri.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val openMap = open("map") { putExtra("highlightPeer", personDeviceId) }
        val openChat = open("chat") {
            putExtra("openChat", personDeviceId)
            putExtra("peerName", personName)
            putExtra(EXTRA_CANCEL_NOTIF_TAG, tag)
            putExtra(EXTRA_CANCEL_NOTIF_ID, id)
            putExtra(EXTRA_CANCEL_NOTIF_TOKEN, NotificationCancelToken.get(context))
        }
        val notification = NotificationCompat.Builder(context, AppNotifications.CHANNEL_ALERTS)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openMap)
            .addAction(R.drawable.ic_notif_message, context.getString(R.string.notif_message_person, personName), openChat)
            .setAutoCancel(true)
            // Who is where is location data: redact it on a locked screen.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        if (stillWanted()) notificationHistory.post(tag, id, notification, personDeviceId)
    }

    /**
     * Tells the contact, in the background, that an alert about them went off here. [alertName] is
     * sent as given; see the callers for why it never names the area.
     */
    fun tellPeer(
        peerPubkey: String,
        type: String,
        alertName: String? = null,
        stillWanted: suspend () -> Boolean = { true }
    ) {
        scope.launch {
            try {
                val (_, pubHex) = keyManager.ensureKeypair()
                val myName = prefs.settings.first().displayName.ifBlank { context.getString(R.string.notif_someone) }
                val event = NostrEvent.rumor(
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.TRACKING_ALERT,
                    content = Json.encodeToString(
                        TrackingAlertPayload(type = type, alertName = alertName, triggerName = myName)
                    ),
                    tags = listOf(listOf("p", peerPubkey)),
                    crypto = crypto
                )
                if (stillWanted()) relayClient.publishEvent(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send a $type tracking alert", e)
            }
        }
    }
}

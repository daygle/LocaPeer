package com.locapeer.beacon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.sos.SosTrouble

private const val CHANNEL_ID_HEARTBEAT = "locapeer_heartbeat"
internal const val NOTIFICATION_ID_HEARTBEAT = 1001

/**
 * The ongoing notification of [HeartbeatService]. [context] is the service itself: its texts follow
 * a language picked while it runs.
 */
internal class HeartbeatNotification(
    private val context: Context,
    private val notificationManager: NotificationManager,
) {
    /** What is wrong with the SOS that is on, if anything. */
    var sosTrouble: SosTrouble? = null

    fun build(isSos: Boolean): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (isSos) context.getString(R.string.notif_sos_active_title) else context.getString(R.string.notification_heartbeat_title)
        val text = context.getString(
            if (isSos) sosTrouble?.title ?: R.string.notif_sos_active_text else R.string.notification_heartbeat_text
        )
        val icon = if (isSos) R.drawable.ic_notif_alert else R.drawable.ic_notif_location
        val color = if (isSos) 0xFFD32F2F.toInt() else 0xFF1976D2.toInt()

        return NotificationCompat.Builder(context, CHANNEL_ID_HEARTBEAT)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setColor(color)
            .setColorized(isSos)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(if (isSos) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_LOW)
            .setCategory(if (isSos) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_SERVICE)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .build()
    }

    fun update(isSos: Boolean) {
        notificationManager.notify(NOTIFICATION_ID_HEARTBEAT, build(isSos))
    }

    fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID_HEARTBEAT,
            context.getString(R.string.channel_name_heartbeat),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_desc_heartbeat)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }
}

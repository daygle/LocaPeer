package com.locapeer.subscriber

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.beacon.HeartbeatService
import com.locapeer.beacon.SharingStoppedNotice
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.onboarding.PermissionManager
import com.locapeer.settings.AppPreferences
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

// Paired with a per-peer tag (notify(tag, id, ...)) since two peers' deviceId hashCodes can
// collide and silently overwrite each other's notification.
internal const val NOTIF_ID_MISSED_HEARTBEAT = 5000
// Remembers, per contact, the heartbeat row an alert was already raised for, so one silence
// episode alerts once instead of on every 15-minute run until the contact reappears.
private const val ALERT_STATE_PREFS = "missed_heartbeat_alerts"

/** Shortest silence that counts as overdue: a tunnel or a patch without signal lasts minutes. */
private const val MIN_OVERDUE_MS = 4 * 60_000L
/** The same during an SOS, where a gap matters sooner; long enough to ride out relay jitter. */
private const val MIN_SOS_OVERDUE_MS = 2 * 60_000L

/**
 * How long after a contact's last update they are overdue, for the missed-update alert and the
 * map pin alike: twice the interval they report, but never less than the minimum above.
 */
internal fun overdueAfterMs(expectedIntervalSeconds: Long, isSos: Boolean): Long =
    (expectedIntervalSeconds * 2_000L).coerceAtLeast(if (isSos) MIN_SOS_OVERDUE_MS else MIN_OVERDUE_MS)

/** Storage key of the last ping [deviceId] was alerted for. */
internal fun missedHeartbeatAlertKey(deviceId: String) = "at:$deviceId"

/**
 * Forget [deviceId]'s alert marker. Contact removal calls this: otherwise the removed
 * contact's pubkey stays on disk in a store nothing else prunes.
 */
internal fun clearMissedHeartbeatAlertState(context: Context, deviceId: String) {
    context.getSharedPreferences(ALERT_STATE_PREFS, Context.MODE_PRIVATE).edit {
        remove(missedHeartbeatAlertKey(deviceId))
    }
}

/** Forget every contact's alert marker; part of "Delete Identity & Erase All Data". */
internal fun clearAllMissedHeartbeatAlertState(context: Context) {
    context.getSharedPreferences(ALERT_STATE_PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
}

@HiltWorker
class MissedHeartbeatWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val heartbeatDao: HeartbeatDao,
    private val peerDao: PeerDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val prefs: AppPreferences,
    private val stoppedNotice: SharingStoppedNotice,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val settings = prefs.settings.first()
        // An active SOS needs the service even with location sharing switched off.
        ensureHeartbeatServiceRunning(settings.heartbeatEnabled || settings.sosActive)
        val receiveContacts = peerDao.getReceiveContacts().first()
        val now = System.currentTimeMillis()

        val notificationManager = applicationContext
            .getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager

        val alertConfigs = sharingConfigDao.getAll().associateBy { it.peerDeviceId }
        val alertState = applicationContext.getSharedPreferences(ALERT_STATE_PREFS, Context.MODE_PRIVATE)

        // One global gate for the whole miss alert pass (Settings -> Privacy): switch off, or
        // quiet hours active. Suppressing the notification on a still-silent contact would
        // otherwise be lost forever, so instead of marking alertState (which would block a
        // later alert for this exact ping) we skip without recording - the next run may
        // re-alert once the window ends.
        val alertsAllowed = settings.alertNotificationsEnabled &&
            !com.locapeer.util.QuietHours.isQuietNow(settings.quietHoursEnabled, settings.quietStartMinute, settings.quietEndMinute)

        for (peer in receiveContacts) {
            if (isStopped) return Result.retry()
            // Missed-heartbeat alerts are per-contact opt-in ("Missed Location Alert"
            // in Contact Settings); most contacts going quiet is not noteworthy.
            val config = alertConfigs[peer.deviceId]
            if (config?.notifyOnMissedHeartbeat != true) continue
            if (!alertsAllowed) continue
            val latest = heartbeatDao.getLatestReceivedHeartbeat(peer.deviceId) ?: continue
            val overdueAfter = overdueAfterMs(latest.expectedIntervalSeconds, latest.isSos)
            // Use receivedAt (stamped by the receiver's own clock at insertion) rather than
            // timestamp (the sender's clock) to avoid false alerts from inter-device clock skew.
            val elapsed = now - latest.receivedAt
            // The contact's app said updates stop on purpose (paused, or outside their schedule):
            // not a missed update. Skipped without recording, so an alert can still follow if the
            // gap ends and nothing arrives within the usual window. Honoured only while this
            // contact's "Respect Planned Pauses" is on (the default, and it covers an indefinite
            // pause). Off, the normal alert timing applies. Never for a device we supervise: its
            // alert is forced on because it is the signal that the device went dark.
            if (holdsAlertForAnnouncedPause(
                    isSupervised = config.isMySupervised,
                    respectPlannedPauses = prefs.respectsPlannedPauses(peer.deviceId),
                    announcedQuietUntilMs = PeerQuietPeriods.quietUntil(applicationContext, peer.deviceId),
                    nowMs = now,
                    graceMs = overdueAfter
                )
            ) continue
            // Already alerted for this exact last-known ping: the contact is still silent, so
            // don't re-alert. A newer ping (they came back, then went quiet again) differs.
            // Keyed on the ping's arrival time, not its row id: SQLite reuses row ids, so after
            // a contact is removed and re-added a new ping could match the old alert's id.
            val alertKey = missedHeartbeatAlertKey(peer.deviceId)
            if (elapsed > overdueAfter && alertState.getLong(alertKey, -1L) != latest.receivedAt) {
                alertState.edit { putLong(alertKey, latest.receivedAt) }
                val minutesAgo = elapsed / 60_000
                // A contact with no name would make the title read "<blank> went quiet".
                val name = peer.displayName.ifBlank { applicationContext.getString(R.string.fallback_unknown) }
                // Unique data URI: extras don't participate in PendingIntent matching
                // (Intent.filterEquals), so without it a requestCode hash collision
                // between two peers would silently share one PendingIntent.
                // Opens the map on the contact's last known position, like the proximity and
                // geofence alerts, rather than the app's start screen.
                val intent = Intent(applicationContext, MainActivity::class.java).apply {
                    setPackage(applicationContext.packageName)
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    data = "locapeer-notif://missed/${peer.deviceId}".toUri()
                    putExtra("navigateTo", "map")
                    putExtra("highlightPeer", peer.deviceId)
                }
                val pi = PendingIntent.getActivity(
                    applicationContext, peer.deviceId.hashCode(), intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                // Lock-screen version keeps the "who went quiet" title but drops the
                // last-seen detail carried in the private text.
                val publicVersion = NotificationCompat.Builder(applicationContext, com.locapeer.util.AppNotifications.CHANNEL_ALERTS)
                    .setSmallIcon(R.drawable.ic_notif_alert)
                    .setContentTitle(applicationContext.getString(R.string.notif_missed_title, name))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
                val notification = NotificationCompat.Builder(applicationContext, com.locapeer.util.AppNotifications.CHANNEL_ALERTS)
                    .setSmallIcon(R.drawable.ic_notif_alert)
                    .setContentTitle(applicationContext.getString(R.string.notif_missed_title, name))
                    .setContentText(applicationContext.getString(R.string.notif_missed_text, minutesAgo.toString()))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicVersion)
                    .build()
                notificationManager.notify(peer.deviceId, NOTIF_ID_MISSED_HEARTBEAT, notification)
            }
        }
        return Result.success()
    }

    /**
     * Watchdog: the heartbeat service is sticky and restarted on boot, but an OEM
     * task killer can take it down without either hook firing - tracking would then
     * silently stop until the app is next opened. This worker already runs every
     * 15 minutes, so re-assert the service here. Started via an alarm PendingIntent
     * because a background worker may not launch a foreground service directly on
     * Android 12+, while EXACT alarm delivery grants the temporary allowlist that
     * can. Inexact delivery gets the FGS-not-allowed allowlist on 12+ and the
     * restart is silently dropped, so fall back to it only when the exact-alarm
     * permission is missing (still correct pre-12, and harmless otherwise).
     */
    private suspend fun ensureHeartbeatServiceRunning(serviceWanted: Boolean) {
        if (!serviceWanted || HeartbeatService.isRunning) return
        val ctx = applicationContext
        if (!PermissionManager.canRestartUnattended(ctx)) stoppedNotice.show().join()
        val hasLocation =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLocation) return
        try {
            val intent = Intent(ctx, HeartbeatService::class.java).apply {
                setPackage(ctx.packageName)
            }
            val pi = PendingIntent.getForegroundService(
                ctx, 0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val alarmManager = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val triggerAt = SystemClock.elapsedRealtime() + 1000L
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                Log.i("MissedHeartbeatWorker", "Heartbeat service not running; scheduled restart")
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                Log.w("MissedHeartbeatWorker", "Heartbeat service not running; exact-alarm permission missing, restart may be blocked")
            }
        } catch (e: Exception) {
            Log.e("MissedHeartbeatWorker", "Failed to schedule heartbeat service restart", e)
        }
    }

    companion object {
        private const val WORK_NAME = "missed_heartbeat_check"

        /**
         * Whether the 15-minute check has a job to do: watch a contact for missed updates
         * ([anyMissedAlertEnabled]; always on for a device we supervise). Restarting a
         * stopped heartbeat service is the service's own backstop alarm's job (see
         * backstopDelayMs), which never fires while the service is
         * healthy, so this check no longer wakes the phone just to duplicate it. While it
         * runs anyway, it still restarts the service if it finds it stopped.
         */
        fun isNeeded(anyMissedAlertEnabled: Boolean): Boolean = anyMissedAlertEnabled

        /** Schedule the check when [needed], cancel it when not. */
        fun reconcile(workManager: WorkManager, needed: Boolean) {
            if (needed) schedule(workManager) else workManager.cancelUniqueWork(WORK_NAME)
        }

        fun schedule(workManager: WorkManager) {
            val request = PeriodicWorkRequestBuilder<MissedHeartbeatWorker>(15, TimeUnit.MINUTES)
                .build()
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}

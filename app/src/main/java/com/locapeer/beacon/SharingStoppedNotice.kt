package com.locapeer.beacon

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.onboarding.PermissionManager
import com.locapeer.settings.AppPreferences
import com.locapeer.util.AppNotifications
import com.locapeer.util.backgroundScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

internal const val NOTIF_ID_SHARING_STOPPED = 1002
private const val TAG = "SharingStoppedNotice"
private const val NOTICE_PREFS = "sharing_stopped_notice"
private const val KEY_HAS_RUN = "hasRun"

/**
 * Tells the user that [HeartbeatService] stopped and can't come back by itself. Shown once for
 * each time the service ran, so a notice the user dismissed doesn't return every few minutes.
 */
@Singleton
class SharingStoppedNotice @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefs: AppPreferences,
    private val notificationHistory: com.locapeer.notifications.NotificationHistory,
) {
    // One thread and a fair lock: a restart right after a refused start must clear its notice.
    private val scope = backgroundScope(TAG, Dispatchers.IO.limitedParallelism(1))
    private val mutex = Mutex()
    private val state get() = context.getSharedPreferences(NOTICE_PREFS, Context.MODE_PRIVATE)

    /** The service runs, so there is nothing to tell any more. */
    fun onServiceRunning(): Job = scope.launch {
        mutex.withLock {
            if (!state.getBoolean(KEY_HAS_RUN, false)) state.edit { putBoolean(KEY_HAS_RUN, true) }
            cancel(context)
        }
    }

    /** The service stopped because neither sharing nor an SOS is on. */
    fun onServiceSwitchedOff(): Job = scope.launch {
        mutex.withLock { state.edit { putBoolean(KEY_HAS_RUN, false) } }
    }

    /** The service is down. Does nothing if neither sharing nor an SOS is on. */
    fun show(): Job = scope.launch {
        mutex.withLock {
            if (!state.getBoolean(KEY_HAS_RUN, false)) return@withLock
            val wanted = try {
                prefs.heartbeatEnabledStrict() || prefs.settings.first().sosActive
            } catch (e: IOException) {
                // It ran and wasn't switched off since.
                Log.w(TAG, "Settings can't be read", e)
                true
            }
            if (!wanted) return@withLock
            state.edit { putBoolean(KEY_HAS_RUN, false) }
            post()
        }
    }

    private fun post() {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            // Opening the app restarts the service; a missing permission is fixed on this screen.
            if (!PermissionManager.canRestartUnattended(context)) putExtra("navigateTo", "permissions")
        }
        val pi = PendingIntent.getActivity(
            context, NOTIF_ID_SHARING_STOPPED, intent,
            // Not UPDATE_CURRENT: the last notice may have led to the permissions.
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AppNotifications.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_alert)
            .setContentTitle(context.getString(R.string.notif_sharing_stopped_title))
            .setContentText(context.getString(R.string.notif_sharing_stopped_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notificationHistory.post(null, NOTIF_ID_SHARING_STOPPED, notification)
    }

    companion object {
        fun cancel(context: Context) =
            context.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID_SHARING_STOPPED)

        /** Part of "Delete Identity & Erase All Data". */
        fun clearAll(context: Context) {
            check(
                context.getSharedPreferences(NOTICE_PREFS, Context.MODE_PRIVATE)
                    .edit().clear().commit()
            ) { "Could not clear the stopped-sharing notice" }
        }
    }
}

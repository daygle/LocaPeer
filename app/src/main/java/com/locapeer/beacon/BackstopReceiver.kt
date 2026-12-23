package com.locapeer.beacon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.locapeer.onboarding.PermissionManager
import com.locapeer.util.launchForBroadcast
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

private const val TAG = "BackstopReceiver"

/** The alarm of [PulseBackstop]. A receiver, so that a start the system refuses doesn't go unnoticed. */
@AndroidEntryPoint
class BackstopReceiver : BroadcastReceiver() {

    @Inject lateinit var stoppedNotice: SharingStoppedNotice

    override fun onReceive(context: Context, intent: Intent) = launchForBroadcast(TAG) {
        val isRetry = intent.getBooleanExtra(EXTRA_IS_RETRY, false)
        if (!wakeService(context, HeartbeatService.isRunning, isRetry)) stoppedNotice.show().join()
    }
}

/** Starts the service, or passes the alarm on to it. Returns false when it stays down. */
internal fun wakeService(context: Context, isRunning: Boolean, isRetry: Boolean): Boolean {
    // Started without these, the service could not go foreground and the app would crash.
    val permitted = PermissionManager.hasLocationPermission(context) && PermissionManager.hasBackgroundLocation(context)
    if (!isRunning && !permitted) return false
    return try {
        context.startForegroundService(Intent(context, HeartbeatService::class.java).setAction(ACTION_PULSE_CHECK)) != null
    } catch (e: IllegalStateException) {
        Log.w(TAG, "The system refused to start the service", e)
        when {
            isRunning -> true
            // An inexact alarm, as used on a low battery, may not start it; an exact one may.
            !isRetry && PermissionManager.canScheduleExactAlarms(context) -> {
                PulseBackstop(context).armRestart(restartDelayMs(startedByAlarm = false))
                true
            }
            else -> false
        }
    }
}

package com.locapeer.beacon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.locapeer.onboarding.PermissionManager
import com.locapeer.settings.AppPreferences
import com.locapeer.util.launchForBroadcast
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import javax.inject.Inject

@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    @Inject lateinit var prefs: AppPreferences
    @Inject lateinit var stoppedNotice: SharingStoppedNotice

    override fun onReceive(context: Context, intent: Intent) {
        // MY_PACKAGE_REPLACED: an app update kills the running service, and without this it
        // stayed down until the user next opened the app. Both broadcasts are exempt from
        // the background foreground-service start restrictions.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        // A failure (e.g. ForegroundServiceStartNotAllowedException) is logged by the helper
        // instead of crashing the process from a coroutine with no handler.
        launchForBroadcast(TAG) {
            val settings = prefs.settings.first()
            // An SOS active before the reboot must resume even with sharing switched off.
            if (!settings.heartbeatEnabled && !settings.sosActive) return@launchForBroadcast
            // From the background, which a boot receiver is, Android 14+ rejects a location
            // service without "Allow all the time". Check up front and tell the user; opening
            // the app starts the service again, and its backstop alarm watches over it from then on.
            if (PermissionManager.canLocateWhenClosed(context)) {
                context.startForegroundService(Intent(context, HeartbeatService::class.java))
                Log.i(TAG, "Heartbeat service restarted after ${intent.action}")
            } else {
                Log.w(TAG, "Heartbeat enabled but not restarted at boot: location access is missing")
                stoppedNotice.show().join()
            }
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}

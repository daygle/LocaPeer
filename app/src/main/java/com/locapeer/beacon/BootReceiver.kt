package com.locapeer.beacon

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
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
            val hasLocation = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            // Starting a location-type FGS from the background (which a boot
            // receiver is) requires background location on Android 14+; with only
            // a while-in-use grant the start is rejected by the system and the
            // service's catch-all masks it as a silent stop. Check up front and tell
            // the user; opening the app starts the service again, and its backstop
            // alarm watches over it from then on.
            val hasBackgroundLocation = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

            if (hasLocation && hasBackgroundLocation) {
                context.startForegroundService(Intent(context, HeartbeatService::class.java))
                Log.i(TAG, "Heartbeat service restarted after ${intent.action}")
            } else {
                Log.w(
                    TAG,
                    "Heartbeat enabled but not restarted at boot: " +
                        "location=$hasLocation backgroundLocation=$hasBackgroundLocation"
                )
                stoppedNotice.show().join()
            }
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}

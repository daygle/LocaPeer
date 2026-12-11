package com.locapeer.sos

import android.content.Context
import android.util.Log
import com.locapeer.util.backgroundScope
import android.content.Intent
import com.locapeer.beacon.ACTION_SOS_OFF
import com.locapeer.beacon.ACTION_SOS_ON
import com.locapeer.beacon.HeartbeatService
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.onboarding.PermissionManager
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SosManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefs: AppPreferences,
    private val sharingConfigDao: PeerSharingConfigDao
) {
    private val scope = backgroundScope("SosManager")
    private val _isSosActive = MutableStateFlow(false)
    val isSosActive: StateFlow<Boolean> = _isSosActive.asStateFlow()
    /** Set by an explicit activate/deactivate so the async restore below can't undo it. */
    @Volatile private var commandIssued = false

    init {
        // Restore SOS state after process death (service is sticky, so it may restart mid-SOS).
        scope.launch {
            if (commandIssued) return@launch
            val persisted = prefs.settings.first().sosActive
            if (persisted && !hasSosRecipient()) {
                // Stuck flag: the process died mid-SOS and every possible SosListener
                // contact row (isSosContact) was subsequently removed (or the flag was left
                // set by a mismatched data restore). Nobody would have received anything, and
                // a plain restore would re-arm a "live" SOS whose broadcast never reaches
                // anyone. Clear it instead of trusting the next manual deactivate.
                Log.w(TAG, "Clearing persisted SOS state: no SOS contacts configured")
                prefs.setSosActive(false)
                return@launch
            }
            _isSosActive.value = persisted
        }
    }

    /** True while at least one contact row is designated as an SOS (kind 1041) recipient. */
    private suspend fun hasSosRecipient(): Boolean = sharingConfigDao.getAll().any { it.isSosContact }

    private companion object {
        private const val TAG = "SosManager"
        /**
         * How long [HeartbeatService] gets to write its SOS confirmation before this device stops
         * claiming one. It writes the flag at the start of its SOS branch, so this only covers
         * process start and the settings read.
         */
        private const val SOS_CONFIRM_WINDOW_MS = 5_000L
    }

    /**
     * Switches SOS on. Returns false when it could not start: no location permission (nothing to
     * alert with, and the service refuses a location foreground start without it), or the
     * foreground service refused the command.
     *
     * The persisted flag is written by [HeartbeatService] only after it really started SOS, so a
     * refused or lost command cannot leave the user with a "live" SOS that sends nobody anything.
     */
    fun activateSos(): Boolean {
        if (!PermissionManager.hasLocationPermission(context)) {
            // The screen asks for the permission and retries, instead of failing silently.
            Log.w(TAG, "SOS not started: location permission is missing")
            return false
        }
        commandIssued = true
        _isSosActive.value = true
        val started = startService(
            Intent(context, HeartbeatService::class.java).apply { action = ACTION_SOS_ON }
        )
        if (!started) {
            _isSosActive.value = false
            scope.launch { prefs.setSosActive(false) }
            return false
        }
        confirmStarted()
        return true
    }

    fun deactivateSos() {
        commandIssued = true
        _isSosActive.value = false
        // An SOS that cannot be turned off on this device must not resume after a restart, so the
        // flag goes now rather than waiting for the service to answer.
        scope.launch { prefs.setSosActive(false) }
        startService(Intent(context, HeartbeatService::class.java).apply { action = ACTION_SOS_OFF })
    }

    /**
     * A command the service never carried out (it could not go foreground, or the process died
     * before it handled the intent) must not keep the SOS button lit. The service's own flag is
     * the proof that SOS is running.
     */
    private fun confirmStarted() {
        scope.launch {
            delay(SOS_CONFIRM_WINDOW_MS)
            if (!_isSosActive.value) return@launch
            val persisted = prefs.settings.first().sosActive
            if (!persisted) {
                Log.w(TAG, "SOS start was not confirmed by the service; clearing the local state")
                _isSosActive.value = false
                prefs.setSosActive(false)
            }
        }
    }

    /** False when the start was refused; an SOS tap must never crash the app. */
    private fun startService(intent: Intent): Boolean = try {
        context.startForegroundService(intent)
        true
    } catch (e: Exception) {
        // Android 12+ refuses a foreground start from the background, and Android 14 throws for a
        // missing foreground service type. Neither may take the app down with the tap.
        Log.e(TAG, "Failed to start the heartbeat service for SOS", e)
        false
    }
}

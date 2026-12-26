package com.locapeer.sos

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import com.locapeer.beacon.ACTION_SOS_OFF
import com.locapeer.beacon.ACTION_SOS_ON
import com.locapeer.beacon.ACTION_STOP
import com.locapeer.beacon.HeartbeatService
import com.locapeer.onboarding.PermissionManager
import com.locapeer.settings.AppPreferences
import com.locapeer.util.backgroundScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SosManager @Inject constructor(
    @ApplicationContext private val context: Context,
    prefs: AppPreferences
) {
    private val handler = Handler(Looper.getMainLooper())
    private val _isSosActive = MutableStateFlow(false)
    val isSosActive = _isSosActive.asStateFlow()
    private val _isSosStarting = MutableStateFlow(false)
    val isSosStarting = _isSosStarting.asStateFlow()
    private val _activeSinceMs = MutableStateFlow<Long?>(null)
    /** When the SOS went on, on the clock that runs since boot; null while it is off. */
    internal val activeSinceMs = _activeSinceMs.asStateFlow()
    private val _startFailed = MutableStateFlow(false)
    /** An SOS was asked for, or was on, and isn't running. */
    internal val startFailed = _startFailed.asStateFlow()

    // The service and map run in the same process. Runtime acknowledgments update the UI
    // immediately; DataStore is only the restart record, written when the user presses the button,
    // so the app may die before the service acts on it. A single writer preserves command order.
    private val restartUpdates = Channel<Boolean>(Channel.CONFLATED)
    private var latestRestartState: Boolean? = null
    private val startTimeout = Runnable {
        _isSosStarting.value = false
        _startFailed.value = true
    }

    init {
        backgroundScope(TAG).launch {
            for (active in restartUpdates) {
                try {
                    prefs.setSosActive(active)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save SOS restart state", e)
                }
            }
        }
    }

    /** Returns false when the OS refuses activation or location permission is unavailable. */
    @MainThread
    fun activateSos(): Boolean {
        if (_isSosActive.value || _isSosStarting.value) return true
        if (!PermissionManager.hasLocationPermission(context)) return false
        if (!startService(ACTION_SOS_ON)) {
            _startFailed.value = true
            return false
        }
        _startFailed.value = false
        saveForRestart(true)
        _isSosStarting.value = true
        handler.postDelayed(startTimeout, SOS_CONFIRM_WINDOW_MS)
        return true
    }

    /** The user was asked for the location permission that an SOS needs, and refused it. */
    @MainThread
    fun onPermissionRefused() {
        _startFailed.value = true
    }

    /** The user gives up on an SOS that didn't start: it must not start by itself later. */
    @MainThread
    fun dropFailedStart() {
        _startFailed.value = false
        if (_isSosActive.value) return
        saveForRestart(false)
        // One that had been running: the service tells the contacts who were alerted.
        if (AlertedContacts.get(context).isNotEmpty()) startService(ACTION_SOS_OFF)
    }

    @MainThread
    fun deactivateSos() {
        saveForRestart(false)
        startService(ACTION_SOS_OFF)
    }

    @MainThread
    internal fun onServiceSosChanged(active: Boolean) {
        _isSosActive.value = active
        _activeSinceMs.value = if (active) _activeSinceMs.value ?: SystemClock.elapsedRealtime() else null
        _startFailed.value = false
        clearStarting()
        saveForRestart(active)
    }

    private fun saveForRestart(active: Boolean) {
        latestRestartState = active
        restartUpdates.trySend(active)
    }

    @MainThread
    internal fun shouldResumeSos(persisted: Boolean): Boolean = latestRestartState ?: persisted

    /**
     * The system refused the start that [action] asked for. An SOS from before the service died, or
     * one just asked for, is kept for the next start, unless this one was to end it.
     */
    @MainThread
    internal fun onServiceStartRefused(action: String?) {
        if (action == ACTION_SOS_OFF || action == ACTION_STOP) onServiceSosChanged(false) else onServiceDestroyed()
    }

    @MainThread
    internal fun onServiceDestroyed() {
        _isSosActive.value = false
        _activeSinceMs.value = null
        if (latestRestartState == true) _startFailed.value = true
        clearStarting()
    }

    private fun clearStarting() {
        handler.removeCallbacks(startTimeout)
        _isSosStarting.value = false
    }

    private fun startService(action: String): Boolean = try {
        context.startForegroundService(Intent(context, HeartbeatService::class.java).setAction(action))
        true
    } catch (e: Exception) {
        Log.e(TAG, "Failed to start the heartbeat service for SOS", e)
        false
    }

    private companion object {
        const val TAG = "SosManager"
        // A late service acknowledgment still lights SOS, and takes the warning back.
        const val SOS_CONFIRM_WINDOW_MS = 5_000L
    }
}

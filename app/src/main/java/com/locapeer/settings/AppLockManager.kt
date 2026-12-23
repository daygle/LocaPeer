package com.locapeer.settings

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import javax.inject.Inject
import javax.inject.Singleton
import com.locapeer.util.backgroundScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/**
 * Process-singleton gate for the app-lock screen.
 *
 * Holds the single source of truth for "is the app currently unlocked?". Lives in the
 * process scope (not a Hilt ViewModel) so the value survives Activity recreation - the
 * lock screen is not the same Activity instance after a configuration change, but it
 * is the same process.
 *
 * Activity [android.app.Activity.onStop] is the wrong hook for tracking background time:
 * it fires on screen rotation and on transient system permission dialogs, which would
 * re-lock the app in moments the user perceives as still using it. [ProcessLifecycleOwner]
 * observes the whole process and emits ON_STOP only when the last Activity in the
 * process passes the lifecycle threshold, so the lock reflects genuine process
 * backgrounding.
 */
@Singleton
class AppLockManager @Inject constructor(
    private val prefs: AppPreferences
) {
    private val scope = backgroundScope("AppLockManager", Dispatchers.Default)

    private val _unlocked = MutableStateFlow<Boolean?>(null)
    /**
     * `null` = lock state not yet read from disk (first frame should show a loading
     * placeholder, not content or the lock screen). `true` = unlocked, `false` = locked.
     */
    val unlocked: StateFlow<Boolean?> = _unlocked.asStateFlow()

    // Written by the ProcessLifecycleOwner ON_STOP callback and read by ON_START and
    // [setUnlocked], which can be called from other threads. @Volatile guarantees each
    // foreground read sees the timestamp the last background write published.
    @Volatile private var backgroundedAtMs: Long = 0L

    // Latest lock settings, mirrored from DataStore so the foreground check can decide
    // synchronously. Reading them in a coroutine on return let the unlocked content render for
    // a frame or two before the relock landed. Null until the first read completes.
    private data class LockConfig(val enabled: Boolean, val timeoutSeconds: Int)
    @Volatile private var lockConfig: LockConfig? = null
    private var observerInstalled = false

    /**
     * Kick off the initial preference read and lifecycle observer without blocking the
     * main thread. The first frame composes with `unlocked == null` (a loading
     * placeholder) and switches to the correct lock/unlock state once the DataStore
     * read resolves - typically a single-digit millisecond disk read on cold start.
     */
    fun onAppStart(readRetryMs: Long = 5_000) {
        scope.launch {
            var readFailed = false
            prefs.lockSettings
                .retryWhen { cause, _ ->
                    if (cause !is Exception) return@retryWhen false
                    // Never interpret an unreadable preference store as "lock disabled".
                    // Locked once per failure, not on every retry: someone who unlocks meanwhile
                    // was locked out again seconds later.
                    if (!readFailed) {
                        readFailed = true
                        lockConfig = LockConfig(true, 0)
                        _unlocked.value = false
                    }
                    android.util.Log.e("AppLockManager", "Cannot read lock settings", cause)
                    delay(readRetryMs)
                    true
                }
                .collect { (enabled, timeout) ->
                    readFailed = false
                    val initial = lockConfig == null
                    lockConfig = LockConfig(enabled, timeout)
                    // Enabling the lock during a session takes effect on backgrounding.
                    if (initial || !enabled) _unlocked.value = !enabled
                }
        }
        installObserverIfNeeded()
    }

    fun setUnlocked(unlocked: Boolean) {
        _unlocked.value = unlocked
        if (unlocked) backgroundedAtMs = 0L
    }

    /**
     * Called when the process is brought to the foreground. If the time spent in the
     * background exceeded the user's grace period, re-lock the app so a fresh
     * biometric/device-credential prompt will fire at the next rendering.
     */
    private fun onProcessForeground() {
        // Capture (and clear) the background timestamp synchronously on the lifecycle
        // callback, before any suspension: the guard below needs to distinguish "no
        // background was recorded" from "just came back".
        val backgroundedAt = backgroundedAtMs
        backgroundedAtMs = 0L
        // No recorded background time means the process never went away (cold start
        // handled by [onAppStart]). Don't auto-relock.
        if (backgroundedAt == 0L) return
        val elapsed = android.os.SystemClock.elapsedRealtime() - backgroundedAt
        val config = lockConfig
        if (config != null) {
            // Decided here, on the lifecycle callback, so the lock is up before the next frame.
            if (config.enabled && elapsed >= config.timeoutSeconds * 1000L) _unlocked.value = false
            return
        }
        // Initial loading already blocks content until the first successful read.
    }

    private fun onProcessBackground() {
        // Recorded synchronously (and unconditionally - the enabled check happens on
        // return). Stamping it from a coroutine after a DataStore read let a quick
        // background -> foreground switch run the foreground check first, see no
        // timestamp, and skip the relock entirely - an "Immediate" lock bypass.
        backgroundedAtMs = android.os.SystemClock.elapsedRealtime()
    }

    private fun installObserverIfNeeded() {
        if (observerInstalled) return
        observerInstalled = true
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val owner: LifecycleOwner = ProcessLifecycleOwner.get()
            owner.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = onProcessForeground()
                override fun onStop(owner: LifecycleOwner) = onProcessBackground()
            })
        }
    }
}

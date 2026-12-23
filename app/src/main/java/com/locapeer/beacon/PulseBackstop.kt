package com.locapeer.beacon

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

private const val TAG = "PulseBackstop"
/** Slack added to the alarm so the handler normally fires first. */
private const val PULSE_BACKSTOP_SLACK_MS = 90_000L
/** Set when the alarm follows a start that failed. */
internal const val EXTRA_IS_RETRY = "isRetry"

/** The alarm that wakes [HeartbeatService] when its own timer is held back or it has died. */
internal class PulseBackstop(private val context: Context) {
    /** When the alarm is armed to fire (elapsedRealtime), or null if not armed. */
    private var armedAtMs: Long? = null

    /**
     * Doze defers both handler callbacks and low-power location fixes, so a phone
     * left untouched can stretch pins far past the stationary interval (and trip
     * peers' missed-heartbeat alerts). This alarm punches through idle and re-runs
     * the pulse check; it is a backstop, not the scheduler - the slack means the
     * handler wins whenever the device is awake, making the check a no-op. It also
     * revives the service if it died: alarm delivery grants the temporary allowlist
     * that permits the foreground-service start.
     */
    fun arm(pulseDelayMs: Long, isSos: Boolean, lowBattery: Boolean) {
        try {
            val slack = if (isSos) 0L else PULSE_BACKSTOP_SLACK_MS
            val triggerAt = SystemClock.elapsedRealtime() + backstopDelayMs(pulseDelayMs, isSos) + slack
            if (!backstopNeedsRearm(armedAtMs, triggerAt, isSos)) return
            // Exact when permitted: on Android 12+ only exact-alarm delivery grants the
            // temporary allowlist that allows the revive-if-died foreground-service
            // start; an inexact alarm still reaches the running service but its
            // allowlist forbids the FGS start (BackstopReceiver then retries or tells
            // the user). Inexact remains the fallback for the pulse-catch-up case.
            // When battery is low, we prefer inexact alarms to save power unless SOS is active.
            set(triggerAt, exact = !lowBattery || isSos, isRetry = false)
            armedAtMs = triggerAt
        } catch (e: Exception) {
            Log.w(TAG, "Failed to arm doze backstop alarm", e)
        }
    }

    /** Starts the service again in [delayMs], after a start that failed. */
    fun armRestart(delayMs: Long) = try {
        set(SystemClock.elapsedRealtime() + delayMs, exact = true, isRetry = true)
    } catch (e: Exception) {
        Log.w(TAG, "Failed to arm the restart alarm", e)
        Unit
    }

    fun cancel() = alarmManager().cancel(alarmIntent(isRetry = false))

    private fun set(triggerAtMs: Long, exact: Boolean, isRetry: Boolean) {
        val alarmManager = alarmManager()
        val pi = alarmIntent(isRetry)
        if (exact && (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms())) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pi)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pi)
        }
    }

    private fun alarmManager() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    // The extra doesn't tell alarms apart: there is only ever one.
    private fun alarmIntent(isRetry: Boolean): PendingIntent = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, BackstopReceiver::class.java).putExtra(EXTRA_IS_RETRY, isRetry),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
}

package com.locapeer.beacon

import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.first

// How often the location is requested and how the service is woken: decisions without any state.

/**
 * Pulse delays at least this long arm the doze backstop for the pulse itself: the alarm
 * catches the pulse up if Doze holds the handler back. Shorter delays (moving, live)
 * don't need that - Doze doesn't engage on a moving device - so they arm it at
 * [WATCHDOG_MIN_DELAY_MS] instead (see [backstopDelayMs]). SOS has [SOS_BACKSTOP_DELAY_MS].
 */
private const val DOZE_BACKSTOP_MIN_DELAY_MS = 300_000L
/**
 * Shortest backstop alarm outside an SOS. Every pulse pushes the alarm out again, so it never fires
 * while the service is healthy; it fires only when pulses stop (the service was killed,
 * or the handler stalled), then revives the service. That makes it the service's only
 * watchdog - the 15-minute WorkManager check no longer duplicates it. Never shorter than
 * this, so a stray reschedule can't start a self-perpetuating chain of exact alarms
 * (alarm -> PULSE_CHECK -> reschedule -> alarm...) at a short cadence.
 */
private const val WATCHDOG_MIN_DELAY_MS = 15 * 60_000L
/** Re-arming the backstop is skipped when the armed alarm is at most this much earlier
 *  than wanted, so live pulses every few seconds don't re-set an exact alarm each time. */
private const val BACKSTOP_REARM_TOLERANCE_MS = 60_000L
/**
 * The backstop during an SOS. A phone lying still goes to sleep between the 15-second pulses, so
 * without a close alarm the position could go unsent for a quarter of an hour. A chain of such
 * alarms is wanted here, and every minute stays under the 72 an hour that Android 12+ allows an
 * app with the exact-alarm permission. Without it Android spaces them further apart.
 */
private const val SOS_BACKSTOP_DELAY_MS = 60_000L
/** Less than [SOS_BACKSTOP_DELAY_MS] by more than two pulses, so a running service keeps moving the
 *  alarm out before it fires. */
private const val SOS_BACKSTOP_REARM_TOLERANCE_MS = 20_000L

/** A pulse due within this much of the cadence still goes out, rather than re-posting a
 *  near-instant wait for the last couple of seconds (timer and scheduling jitter). */
internal const val CADENCE_EARLY_TOLERANCE_MS = 2_000L

/**
 * When the next pulse is due by elapsedRealtime. The handler that normally runs it counts only the
 * time the CPU is awake, and with the screen off that is a few seconds in each minute, even while
 * driving. Location fixes do wake the phone, so each one checks here whether a pulse is overdue.
 */
internal class PulseDue {
    private var dueAtMs: Long? = null

    fun scheduled(delayMs: Long, nowMs: Long) {
        // Fixes come about as far apart as pulses are, or half that: one that lands a moment early
        // must not leave the pulse to the next one. Live pulses are only seconds apart.
        dueAtMs = nowMs + delayMs - minOf(CADENCE_EARLY_TOLERANCE_MS, delayMs / 10)
    }

    fun isDue(nowMs: Long): Boolean = dueAtMs?.let { nowMs >= it } == true
}

/** How far out to arm the backstop alarm for a pulse [pulseDelayMs] away. */
internal fun backstopDelayMs(pulseDelayMs: Long, isSos: Boolean = false): Long = when {
    isSos -> maxOf(pulseDelayMs, SOS_BACKSTOP_DELAY_MS)
    pulseDelayMs >= DOZE_BACKSTOP_MIN_DELAY_MS -> pulseDelayMs
    else -> WATCHDOG_MIN_DELAY_MS
}

/**
 * When to try again after the service could not start: soon, in case an SOS has to resume. If the
 * alarm made that attempt, another one so soon is unlikely to do better.
 */
internal fun restartDelayMs(startedByAlarm: Boolean): Long =
    if (startedByAlarm) WATCHDOG_MIN_DELAY_MS else SOS_BACKSTOP_DELAY_MS

/** Whether an alarm armed for [armedAtMs] (null = none) must be re-armed for [wantedAtMs]. */
internal fun backstopNeedsRearm(armedAtMs: Long?, wantedAtMs: Long, isSos: Boolean = false): Boolean =
    armedAtMs == null || armedAtMs > wantedAtMs ||
        wantedAtMs - armedAtMs > if (isSos) SOS_BACKSTOP_REARM_TOLERANCE_MS else BACKSTOP_REARM_TOLERANCE_MS

/** Stationary GPS poll when only GPS can notice a departure, for the first minutes of a
 *  stay (see [stationaryPollMs]). */
private const val STATIONARY_POLL_MS = 30_000L
/**
 * Stationary GPS poll while Activity Recognition's motion sensors confirm the device is
 * still. AR then detects the departure itself (STILL -> walking/vehicle re-raises the
 * cadence and GPS power at once), so the poll is only a backstop for a transition AR
 * misses. Stationary is where the device spends most of its time, so this is the
 * single biggest location-power saving.
 */
internal const val STATIONARY_AR_STILL_POLL_MS = 120_000L

/**
 * Stationary poll steps while only GPS can notice a departure: how long the device has
 * been settled -> poll. A departure is most likely soon after arriving (a quick stop), so
 * the poll starts fast and relaxes over a long stay, ending at the AR-still backstop.
 */
private val STATIONARY_POLL_STEPS = listOf(
    10 * 60_000L to STATIONARY_POLL_MS,
    30 * 60_000L to 60_000L,
)

/**
 * Stationary GPS poll. With Activity Recognition confirming stillness (or Battery Saver
 * on) it is the [STATIONARY_AR_STILL_POLL_MS] backstop. Without it, only GPS can notice a
 * departure, so it follows [STATIONARY_POLL_STEPS] by how long the device has been
 * settled ([stationaryForMs]), ending at the same backstop.
 */
internal fun stationaryPollMs(arConfirmsStill: Boolean, powerSaving: Boolean, stationaryForMs: Long): Long {
    if (arConfirmsStill || powerSaving) return STATIONARY_AR_STILL_POLL_MS
    return STATIONARY_POLL_STEPS.firstOrNull { (until, _) -> stationaryForMs < until }?.second
        ?: STATIONARY_AR_STILL_POLL_MS
}

/** When the stationary poll next relaxes, measured from settling; null once at its slowest. */
internal fun nextStationaryPollStepMs(stationaryForMs: Long): Long? =
    STATIONARY_POLL_STEPS.firstOrNull { (until, _) -> stationaryForMs < until }?.first

/** Moving GPS poll while only the GPS classifier can notice a change of motion. */
private const val MOVING_POLL_MS = 30_000L
/**
 * On-foot and cycling GPS poll while Activity Recognition is live. AR's motion sensors
 * report a switch into a vehicle (or to STILL) themselves, so GPS no longer has to sample
 * at the rate the speed classifier would need to catch it alone. Still at least one fix
 * per default walking/running/cycling interval, so every pulse carries a fresh position.
 */
private const val ON_FOOT_AR_POLL_MS = 60_000L
/** Slowest driving GPS poll, for longer driving intervals (see [drivingPollMs]). Bounds how
 *  old the position a pulse carries can be, which matters most at driving speed. */
private const val DRIVING_MAX_POLL_MS = 60_000L
/** Bounds of the low-battery GPS poll (see [lowBatteryPollMs]). */
private const val LOW_BATTERY_MIN_POLL_MS = 120_000L
private const val LOW_BATTERY_MAX_POLL_MS = 600_000L

/**
 * GPS poll below 20% battery: about three fixes per low-battery heartbeat instead of a
 * fixed 2-minute poll (15 fixes per default 30-minute heartbeat). Capped at 10 minutes so
 * a departure or geofence crossing is still noticed within one poll.
 */
internal fun lowBatteryPollMs(lowBatteryCadenceMs: Long): Long =
    (lowBatteryCadenceMs / 3).coerceIn(LOW_BATTERY_MIN_POLL_MS, LOW_BATTERY_MAX_POLL_MS)

/**
 * GPS poll for a moving cadence state. Walking, running and cycling relax to
 * [ON_FOOT_AR_POLL_MS] while Activity Recognition is live ([arFeedLive]). UNKNOWN (no
 * classification yet) keeps the fast poll so the classifier settles quickly, and driving
 * has its own rule (see [drivingPollMs]).
 */
internal fun movingPollMs(cadenceState: MotionState, arFeedLive: Boolean): Long = when (cadenceState) {
    MotionState.WALKING, MotionState.RUNNING, MotionState.CYCLING ->
        if (arFeedLive) ON_FOOT_AR_POLL_MS else MOVING_POLL_MS
    else -> MOVING_POLL_MS
}

/**
 * GPS poll while driving: about four fixes per heartbeat, so a driving interval of up to two
 * minutes (the default is one) keeps [MOVING_POLL_MS] and a longer one relaxes, to
 * [DRIVING_MAX_POLL_MS] at most. Only while Activity Recognition says the device is in a
 * vehicle ([arConfirmsDriving]): its next transition then reports the stop. Otherwise GPS has
 * to notice the arrival itself, over several fixes, and the fast poll stays.
 */
internal fun drivingPollMs(drivingCadenceMs: Long, arConfirmsDriving: Boolean): Long =
    if (arConfirmsDriving) (drivingCadenceMs / 4).coerceIn(MOVING_POLL_MS, DRIVING_MAX_POLL_MS)
    else MOVING_POLL_MS

/**
 * Max age of the first fix after a location request is rebuilt. A rebuild that raises
 * accuracy or samples faster (or starts the stream) demands a genuinely fresh fix: the fix
 * the old profile would carry is exactly what the change exists to improve on. A rebuild
 * that only relaxes the profile - a boost ending, the stationary poll slowing - may reuse a
 * fix up to one old poll old, which the old stream would have delivered anyway, instead of
 * computing a new one on the spot. Priority constants grow as power falls.
 */
internal fun firstFixMaxAgeMs(oldPriority: Int, oldPollMs: Long, newPriority: Int, newPollMs: Long): Long =
    if (oldPollMs > 0L && newPriority >= oldPriority && newPollMs >= oldPollMs) oldPollMs else 0L

/** One power policy for the location stream and one-shot arrival fixes. */
internal fun accurateFixPriority(batterySaver: Boolean, lowBattery: Boolean, isSos: Boolean): Int =
    if ((batterySaver || lowBattery) && !isSos) Priority.PRIORITY_BALANCED_POWER_ACCURACY else Priority.PRIORITY_HIGH_ACCURACY

/** How often a moving phone takes a location that another app asked for (see [minUpdateIntervalMs]). */
private const val SHARED_FIX_INTERVAL_MS = 5_000L

/**
 * The closest together that locations are taken. [pollMs] is what this app asks for. While another
 * app, such as a navigation app, has the phone locate itself more often, those locations come at no
 * cost to GPS and make the trail much finer ([useSharedFixes]). Half the poll otherwise.
 */
internal fun minUpdateIntervalMs(pollMs: Long, useSharedFixes: Boolean): Long =
    if (useSharedFixes) minOf(pollMs / 2, SHARED_FIX_INTERVAL_MS) else pollMs / 2

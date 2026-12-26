package com.locapeer.beacon

import com.locapeer.settings.AppSettings
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AdaptiveIntervalManager @Inject constructor(
    private val liveViewRegistry: LiveViewRegistry
) {

    @Volatile private var isSosMode = false
    @Volatile private var currentMotionState = MotionState.UNKNOWN
    @Volatile private var batteryLevel = 100
    @Volatile private var powerSaving = false

    fun setSosMode(enabled: Boolean) { isSosMode = enabled }
    fun updateMotionState(state: MotionState) { currentMotionState = state }
    fun updateBattery(level: Int) { batteryLevel = level }
    fun updatePowerSaving(enabled: Boolean) { powerSaving = enabled }
    fun isLowBattery(): Boolean = batteryLevel < 20

    /** True when a contact is actively viewing this device's location AND the battery can
     *  afford the fast cadence. Low battery deliberately suppresses live mode: unlike SOS,
     *  a viewer's convenience must not defeat battery protection. */
    fun isLiveViewActive(allowBoost: Boolean): Boolean =
        allowBoost && batteryLevel >= 20 && liveViewRegistry.isActive()

    /** Pubkeys of the contacts currently watching live (see [LiveViewRegistry.activeViewers]). */
    fun liveViewers(): Set<String> = liveViewRegistry.activeViewers()

    fun getIntervalMillis(settings: AppSettings): Long {
        if (isSosMode) return 15_000L
        // Low battery is handled by cadenceIntervalMillis, and isLiveViewActive refuses the
        // boost below 20% too, so no separate low-battery branch is needed here.
        // A contact with our pin selected pulls updates to the chosen live cadence, but only
        // while their lease is live; it lapses seconds after they deselect us.
        if (isLiveViewActive(settings.allowLiveBoost)) return liveIntervalMillis(settings)
        return cadenceIntervalMillis(settings)
    }

    /**
     * The user's chosen live update interval (see [LIVE_UPDATE_INTERVAL_OPTIONS_S]), relaxed to
     * [LIVE_VIEW_RELAXED_INTERVAL_MS] while the device is still, since the pin isn't going
     * anywhere, or while Battery Saver is on. [maybeDeparting] lifts the stationary limit so a
     * possible departure is confirmed quickly.
     */
    fun liveIntervalMillis(settings: AppSettings, maybeDeparting: Boolean = false): Long {
        val chosen = normalizeLiveUpdateIntervalSeconds(settings.liveUpdateIntervalSeconds) * 1000L
        val still = currentMotionState == MotionState.STATIONARY && !maybeDeparting
        return if (still || powerSaving) chosen.coerceAtLeast(LIVE_VIEW_RELAXED_INTERVAL_MS) else chosen
    }

    /**
     * The user's configured cadence for the current battery and motion state, ignoring any
     * live-view boost (SOS is also excluded; it is handled separately by callers). Live
     * pulses exist only so a watching contact sees a moving pin; local history keeps to
     * this cadence so a watched drive doesn't fill history with a point every few seconds.
     */
    fun cadenceIntervalMillis(settings: AppSettings): Long {
        if (batteryLevel < 20) return (settings.lowBatteryIntervalMinutes * 60_000L).coerceAtLeast(60_000L)
        return motionIntervalMillis(currentMotionState, settings)
            .coerceAtLeast(15_000L) // Minimum 15 seconds to avoid battery drain and relay spam
    }

    private fun motionIntervalMillis(state: MotionState, settings: AppSettings): Long = when (state) {
        MotionState.STATIONARY -> settings.stationaryIntervalMinutes * 60_000L
        MotionState.WALKING -> settings.walkingIntervalMinutes * 60_000L
        MotionState.RUNNING -> settings.runningIntervalMinutes * 60_000L
        MotionState.CYCLING -> settings.cyclingIntervalMinutes * 60_000L
        MotionState.DRIVING -> settings.drivingIntervalMinutes * 60_000L
        MotionState.UNKNOWN -> settings.walkingIntervalMinutes * 60_000L
    }
}

/**
 * How long until the next normal (cadence) heartbeat is due, given when the last one was
 * written ([lastCadenceElapsedMs], 0 = none yet). 0 when it is due now or overdue. The pulse
 * loop uses it so a pulse that lands early - e.g. the one that finds a live-view session just
 * ended - waits out the remainder instead of sending every contact an off-cadence heartbeat.
 */
internal fun remainingCadenceMs(lastCadenceElapsedMs: Long, nowElapsedMs: Long, cadenceMs: Long): Long =
    if (lastCadenceElapsedMs == 0L) 0L
    else (cadenceMs - (nowElapsedMs - lastCadenceElapsedMs)).coerceAtLeast(0L)

/**
 * What the next pulse is timed from: the last pulse of any kind while a contact watches live, else
 * the last cadence attempt. Live pulses are extra, so timing the next regular heartbeat from one
 * would put it off by up to a whole interval each time someone stops watching.
 */
internal fun pulseAnchorMs(lastPulseElapsedMs: Long, lastAttemptElapsedMs: Long, liveView: Boolean): Long =
    if (liveView || lastAttemptElapsedMs == 0L) lastPulseElapsedMs else lastAttemptElapsedMs

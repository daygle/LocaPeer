package com.locapeer.beacon

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.data.entity.ReadingStatus
import com.locapeer.data.entity.RejectReason
import com.locapeer.nostr.NostrEvent
import com.locapeer.data.entity.effectivePrecision
import com.locapeer.data.entity.scheduleRules
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sharing.isActiveSupervisor
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.util.GeoMath
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.serialization.json.Json
import java.time.Instant
import com.locapeer.sos.SosManager
import java.util.TimeZone
import javax.inject.Inject

private const val TAG = "HeartbeatService"
const val CHANNEL_ID_HEARTBEAT = "locapeer_heartbeat"
const val NOTIFICATION_ID_HEARTBEAT = 1001
const val ACTION_SOS_ON = "com.locapeer.SOS_ON"
const val ACTION_SOS_OFF = "com.locapeer.SOS_OFF"
const val ACTION_STOP = "com.locapeer.STOP_HEARTBEAT"
const val ACTION_PULSE_CHECK = "com.locapeer.PULSE_CHECK"
// A contact just started viewing our location: break out of the current sleep and pulse
// at the live cadence now (the LiveViewRegistry lease drives the ongoing interval).
const val ACTION_LIVE_VIEW = "com.locapeer.LIVE_VIEW"
const val ACTION_ACTIVITY_TRANSITION = "com.locapeer.ACTIVITY_TRANSITION"
const val ACTION_REFRESH_ACTIVITY_RECOGNITION = "com.locapeer.REFRESH_ACTIVITY_RECOGNITION"

/** Slack added to the doze-backstop alarm so the handler normally fires first. */
private const val PULSE_BACKSTOP_SLACK_MS = 90_000L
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

/** How far out to arm the backstop alarm for a pulse [pulseDelayMs] away. */
internal fun backstopDelayMs(pulseDelayMs: Long, isSos: Boolean = false): Long = when {
    isSos -> maxOf(pulseDelayMs, SOS_BACKSTOP_DELAY_MS)
    pulseDelayMs >= DOZE_BACKSTOP_MIN_DELAY_MS -> pulseDelayMs
    else -> WATCHDOG_MIN_DELAY_MS
}

/** Whether an alarm armed for [armedAtMs] (null = none) must be re-armed for [wantedAtMs]. */
internal fun backstopNeedsRearm(armedAtMs: Long?, wantedAtMs: Long, isSos: Boolean = false): Boolean =
    armedAtMs == null || armedAtMs > wantedAtMs ||
        wantedAtMs - armedAtMs > if (isSos) SOS_BACKSTOP_REARM_TOLERANCE_MS else BACKSTOP_REARM_TOLERANCE_MS
/** A pulse due within this much of the cadence still goes out, rather than re-posting a
 *  near-instant wait for the last couple of seconds (timer and scheduling jitter). */
private const val CADENCE_EARLY_TOLERANCE_MS = 2_000L
/** Re-check cadence while suspended when the schedule can never match (all-empty
 *  day masks), where there is no next-window time to sleep towards. */
private const val NEVER_ACTIVE_RECHECK_MS = 3_600_000L
/** Ignore cached last-known locations older than this when pre-seeding at startup. */
private const val MAX_SEED_AGE_MS = 10 * 60_000L
/**
 * How long to hold high-accuracy GPS after the device leaves a settled place, so the
 * classifier gets clean speed to reach the right moving state (notably DRIVING, the
 * only state that otherwise requests high accuracy) instead of being stuck on the
 * coarse fixes used while stationary. Auto-expires back to the settled profile.
 */
private const val CLASSIFY_BOOST_MS = 45_000L
/**
 * How long to hold high-accuracy GPS right after the device *settles* into STATIONARY,
 * so a single sharp fix can anchor the resting pin before GPS relaxes to the low-power
 * profile it uses for the rest of the stay. Stationary is where the device spends most
 * of its time and its pin is the one peers watch most, yet its coarse network fixes can
 * sit hundreds of metres off; one short burst per settle buys a sharp anchor for a
 * small, bounded battery cost. Auto-expires back to the stationary profile.
 */
private const val STATIONARY_ANCHOR_BOOST_MS = 20_000L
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
private const val STATIONARY_AR_STILL_POLL_MS = 120_000L
/**
 * Freshness bound on the fix requested by the Activity Recognition arrival fast path.
 * Zero forces a new fix: a cached reading from the last driving poll could be tens of
 * seconds old and hundreds of metres behind where the device actually stopped.
 */
private const val ARRIVAL_FIX_MAX_AGE_MS = 0L
/** How long the AR arrival fast path waits for that fresh fix before giving up (the
 *  normal GPS transition still covers the arrival at its slower pace). */
private const val ARRIVAL_FIX_TIMEOUT_MS = 10_000L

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
 * minutes (the default) keeps [MOVING_POLL_MS] and a longer one relaxes, to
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

@AndroidEntryPoint
class HeartbeatService : LifecycleService() {

    companion object {
        /** Process-local liveness flag so the watchdog worker can detect a dead service. */
        @Volatile var isRunning = false
            private set

        /**
         * Ask a running service to re-check the Activity Recognition permission. Called when
         * the app returns to the foreground and when the permission screen sees
         * ACTIVITY_RECOGNITION turn on, so a grant made after the service started takes effect
         * without a restart. Ignored when the service is not running: its start path registers
         * the subscription itself.
         */
        fun requestActivityRecognitionRefresh(context: Context) {
            if (!isRunning) return
            try {
                context.startService(
                    Intent(context, HeartbeatService::class.java)
                        .setAction(ACTION_REFRESH_ACTIVITY_RECOGNITION)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Activity Recognition refresh request failed", e)
            }
        }
    }

    @Inject lateinit var keyManager: KeyManager
    @Inject lateinit var crypto: CryptoUtils
    @Inject lateinit var relayClient: NostrRelayClient
    @Inject lateinit var peerDao: PeerDao
    @Inject lateinit var sharingConfigDao: PeerSharingConfigDao
    @Inject lateinit var heartbeatDao: HeartbeatDao
    @Inject lateinit var prefs: AppPreferences
    @Inject lateinit var sosManager: SosManager
    @Inject lateinit var arrivalAnnouncer: com.locapeer.geofence.ArrivalAnnouncer
    @Inject lateinit var intervalManager: AdaptiveIntervalManager
    @Inject lateinit var notificationManager: NotificationManager

    private lateinit var fusedLocation: FusedLocationProviderClient
    private val handler = Handler(Looper.getMainLooper())
    private val locationFilter = LocationFilter()
    // Among fixes that clear the filter, picks the sharpest still-current one to report,
    // rather than whichever landed last before the pulse (see FixSelector).
    private val fixSelector = FixSelector()
    // Anchors each stationary stay and judges displacement-based exits, corroborating
    // them across two fixes so a single glitch can't fake one (see StationaryExitDetector).
    private val stationaryExit = StationaryExitDetector()
    // Per-pulse counters over the pipeline's decisions, logged one line per pulse so
    // the tunables can be calibrated from real-world logs (see PipelineDiagnostics).
    private val diagnostics = PipelineDiagnostics()

    @Volatile private var lastLat = 0.0
    @Volatile private var lastLng = 0.0
    @Volatile private var lastAccuracy = 0f
    @Volatile private var lastSpeed = 0f
    @Volatile private var lastBearing = 0f
    @Volatile private var lastAltitude = 0.0
    /** UTC capture time of the fix currently behind lastLat/lastLng (0 = unknown). */
    @Volatile private var lastFixCapturedAtMs = 0L
    /** Provider behind the reported fix ("gps", "network", ...); empty when unknown. */
    @Volatile private var lastFixProvider = ""
    /**
     * Monotonic capture time of the same fix (Location.elapsedRealtimeNanos, 0 = unknown).
     * Fix age is measured on this clock: the wall clock can be set hours off by the user,
     * which would make every fresh fix look stale and silently stop sharing.
     */
    @Volatile private var lastFixElapsedNanos = 0L
    /**
     * Consecutive cadence attempts rejected by the sharing quality gate. Drives the bounded
     * backoff in [AttemptCadence]; reset by the first accepted attempt.
     */
    private var consecutiveRejections = 0
    private var currentSettings = AppSettings()

    /**
     * Latest end (epoch seconds) of a temporary share with a contact we actually send to (share
     * role, not paused), or 0. A temporary share overrides the overall schedule, so while one
     * runs the service keeps location on and sends to that contact even off-schedule.
     */
    @Volatile private var tempShareEndsAtSec = 0L

    private fun tempShareRunning(): Boolean = tempShareEndsAtSec > System.currentTimeMillis() / 1000L

    /** Whether location should be collected at all right now: SOS, or - with location sharing
     *  switched on - the overall schedule, a running temporary share, or active supervision. */
    private fun sharingWindowOpen(): Boolean =
        isSos || (currentSettings.heartbeatEnabled && (
            SharingSchedule.isActive(currentSettings.globalScheduleRules) || tempShareRunning() ||
                supervisionOverridesSchedule(currentSettings)
            ))

    /** While supervised, the overall schedule can't cut location off from the supervisor: a
     *  schedule set before supervision began (or during an approved unlock) must not silently
     *  defeat it, the same as the per-contact pause and schedule. */
    private fun supervisionOverridesSchedule(settings: AppSettings): Boolean =
        settings.supervisionActive && settings.supervisorPubkey.isNotEmpty()
    @Volatile private var isSos = false
    /** True once an explicit SOS on/off command arrived; blocks the persisted-state
     *  restore, which could otherwise read a stale flag mid-write and undo the command. */
    @Volatile private var sosCommandReceived = false
    @Volatile private var currentMotionState = MotionState.UNKNOWN
    /** AR-driven fast path for an arrival (see [ArArrivalPulse]). */
    private val arArrivalPulse = ArArrivalPulse()
    /** Position the AR fast path shared for the current stop, so the later GPS
     *  moving -> STATIONARY transition does not pulse a second time for the same place.
     *  Set only when the AR arrival reading passes the sharing gate (see
     *  [broadcastHeartbeat]); null when no AR arrival is outstanding. Kept as a position
     *  rather than a flag so an AR STILL at a red light can never suppress the GPS pulse
     *  for the real destination further on (see [ArrivalPulse.isSameStop]). */
    private var arrivalPulseSentAt: ReportedStop? = null
    /** Set when the AR fast path queues its pulse, and consumed by the next heartbeat
     *  attempt. A pulse cancelled before it runs must not be taken for a delivered
     *  arrival, or the GPS fallback for the same stop would be suppressed. */
    private var arrivalPulsePending = false
    /** Set when the GPS classifier's moving -> STATIONARY transition queues its arrival
     *  pulse, and consumed by the next heartbeat attempt like [arrivalPulsePending]. */
    private var gpsArrivalPulsePending = false
    /** True once the Activity Recognition transition subscription is active. */
    private var activityRecognitionRegistered = false
    private var arGeneration = 0L
    // Play services can restart the process with a transition before settings have loaded.
    private var startupTransition: Intent? = null
    /**
     * Latest sensor-based reading from Activity Recognition, or null until the first
     * transition fires (also when AR is unavailable or its permission was denied).
     * Fused with [currentMotionState] to produce the stored/broadcast label - see
     * [MotionFusion.fuse]. Interval selection stays keyed off the GPS state.
     */
    @Volatile private var arMotionState: MotionState? = null
    /** Elapsed-time stamp of the last AR transition (any type, including a repeat of the
     *  current state), so [arIsStale] can strip a silently-dead AR feed of its authority. */
    @Volatile private var arMotionStateAtMs = 0L
    /** The cadence state last pushed into [intervalManager], so [refreshCadenceState]
     *  can detect changes that arrive without a new GPS/AR event (an AR reading going
     *  stale between pulses). */
    private var appliedCadenceState = MotionState.UNKNOWN
    private var candidateMotionState = MotionState.UNKNOWN
    private var candidateMotionCount = 0
    private var prevFixLat = 0.0
    private var prevFixLng = 0.0
    private var prevFixElapsedNs = 0L
    private var prevFixAccuracy = 0f
    private var wasLowBattery = false
    // System Battery Saver state the GPS request was last built for (see isPowerSaving).
    private var wasPowerSaving = false
    // Tracks the live-view state applied to the GPS request, so the pulse loop can relax
    // the profile when the last viewer's lease lapses (see the runnable).
    private var wasLiveView = false
    // The AR-still state the GPS request was last built for, so an AR transition that
    // changes only the stationary poll (not the cadence) still rebuilds the request.
    private var appliedArConfirmsStill = false
    // The AR-liveness the GPS request was last built for: the on-foot poll relaxes while
    // AR is live (see movingPollMs), so the first AR reading - or losing AR - rebuilds it.
    private var appliedArFeedLive = false
    // Whether AR said "in a vehicle" when the GPS request was last built (see drivingPollMs).
    private var appliedArConfirmsDriving = false
    // The power priority and poll the location request was last built with (0 = none since
    // the stream last stopped), so a rebuild can tell a relaxation from a tightening.
    private var appliedPriority = Priority.PRIORITY_HIGH_ACCURACY
    private var appliedPollMs = 0L
    /** When the backstop alarm is armed to fire (elapsedRealtime), or null if not armed. */
    private var armedBackstopAtMs: Long? = null
    @Volatile private var lastPulseElapsedMs = 0L
    /** Set by [pulseNow]: the next pulse is a deliberate early one (first fix, confirmed
     *  departure, SOS, fresh fix after a schedule gap) and must not wait out the cadence. */
    @Volatile private var forcePulse = false
    /** Elapsed time of the last cadence ATTEMPT (0 = none yet), accepted or rejected. While
     *  a contact is watching live, pulses run every few seconds but a reading is only stored
     *  once the user's normal cadence has elapsed since this point. Rejected attempts count
     *  too: deriving the cadence from the last success is what let a run of rejections leave
     *  no trace and stall the timeline. */
    @Volatile private var lastAttemptElapsedMs = 0L
    /** Elapsed-time deadline until which GPS is boosted to high accuracy (see CLASSIFY_BOOST_MS). */
    @Volatile private var classificationBoostUntilMs = 0L
    /** Elapsed-time deadline until which GPS stays high-accuracy after settling, to sharpen
     *  the resting anchor before relaxing to the stationary profile (see STATIONARY_ANCHOR_BOOST_MS). */
    @Volatile private var stationaryAnchorBoostUntilMs = 0L
    /** When the cadence state last became STATIONARY (elapsedRealtime), for the GPS-only
     *  stationary poll that relaxes over a long stay (see stationaryPollMs). */
    private var stationarySinceMs = 0L
    /**
     * True while location updates are stopped because the global schedule is inactive,
     * so the pulse that finds the schedule open again knows to restart GPS. Probing
     * "was the previous minute inactive?" instead is wrong whenever the pulse interval
     * exceeds one minute: the first in-window pulse usually lands well past the first
     * minute, the check reads the window as already-open, and GPS stays off for the
     * whole active window while stale coordinates keep being broadcast.
     */
    @Volatile private var gpsSuspendedBySchedule = false
    /**
     * True from the moment GPS resumes after a schedule suspension until the first live
     * fix lands. While set, pulses skip the broadcast: the cached position predates the
     * off-window (the device may have moved for hours with GPS off) and must not be
     * shipped stamped with the current time. Peers seeing silence until a real fix
     * exists beats peers seeing a confidently-wrong pin. SOS bypasses this everywhere -
     * a stale emergency position still beats none.
     */
    @Volatile private var awaitingFreshFix = false

    private var isStarted = false
    /** Set once startup has loaded settings and restored any persisted SOS. */
    @Volatile private var startupComplete = false

    private val streamHealth = LocationStreamHealth()
    private var recoveryBoostUntilMs = 0L
    private var retryStalePulse = false

    private val locationWatchdog = Runnable { checkLocationStream() }

    private fun scheduleLocationWatchdog() {
        handler.removeCallbacks(locationWatchdog)
        streamHealth.delayMs(SystemClock.elapsedRealtime())?.let {
            handler.postDelayed(locationWatchdog, it)
        }
    }

    private fun checkLocationStream() {
        if (!isStarted || gpsSuspendedBySchedule) return
        if (!sharingWindowOpen()) {
            suspendLocationUpdatesForSchedule()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!streamHealth.recoverIfDue(now)) {
            scheduleLocationWatchdog()
            return
        }
        Log.w(TAG, "Location request failed or stopped delivering fresh fixes. Renewing subscription.")
        // A short acquisition window also works when the previous state was STILL.
        // The normal request builder continues to enforce power saver and low battery.
        recoveryBoostUntilMs = now + CLASSIFY_BOOST_MS
        handler.removeCallbacks(locationBoostDowngrade)
        handler.postDelayed(locationBoostDowngrade, CLASSIFY_BOOST_MS)
        // A stalled stream has no fix worth replaying: demand a fresh one.
        appliedPollMs = 0L
        updateLocationRequest()
    }

    private fun stopLocationWatchdog() {
        streamHealth.stop()
        handler.removeCallbacks(locationWatchdog)
        recoveryBoostUntilMs = 0L
        retryStalePulse = false
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            if (!isStarted || gpsSuspendedBySchedule || !sharingWindowOpen()) return
            result.lastLocation?.let { loc ->
                // Outlier fixes are dropped wholesale - before motion
                // classification too, since a glitch fix also poisons the
                // displacement-derived speed of the fix after it.
                if (!locationFilter.accept(loc.latitude, loc.longitude, loc.accuracy, loc.elapsedRealtimeNanos)) {
                    diagnostics.onFilterRejected()
                    Log.d(TAG, "Dropped implausible fix: acc=${loc.accuracy}m")
                    return
                }
                diagnostics.onFixAccepted()
                // Set when a confirmed exit still has to pulse once THIS fix is processed.
                var exitConfirmed = false
                // Displacement-based stationary exit, evaluated BEFORE the speed baseline
                // and the selector so an uncorroborated exit-candidate fix can be withheld
                // wholesale, exactly like a filter rejection. At the stationary cadence the
                // filter's stale-accept always applies, so a one-off sharp glitch kilometres
                // away reaches here looking legitimate; trusting it immediately (the old
                // behaviour) painted the glitch for peers and history and let it poison the
                // next fix's derived speed. Instead the candidate only boosts GPS - the
                // corroborating fix ~15-30s later confirms a real exit, while a fix back at
                // the anchor unmasks the glitch, which then never reports at all.
                if (currentMotionState == MotionState.STATIONARY) {
                    when (stationaryExit.evaluate(loc.latitude, loc.longitude, loc.accuracy, loc.elapsedRealtimeNanos)) {
                        StationaryExitDetector.Verdict.CANDIDATE -> {
                            diagnostics.onExitCandidateHeld()
                            Log.d(TAG, "Stationary exit candidate held for corroboration (acc=${loc.accuracy}m)")
                            beginClassificationBoost()
                            updateLocationRequest()
                            return
                        }
                        StationaryExitDetector.Verdict.EXIT -> {
                            diagnostics.onExitConfirmed()
                            currentMotionState = MotionState.UNKNOWN
                            candidateMotionCount = 0
                            arrivalPulseSentAt = null
                            arArrivalPulse.cancel()
                            // The device has PROVABLY left the anchor, so an AR STILL is
                            // wrong about right now whatever its age (fresh = AR lagging a
                            // trip start; stale = the transition was missed entirely). Drop
                            // it so the label and cadence follow the GPS classifier until
                            // the next AR event repopulates the reading - GPS scatter can't
                            // reach here, since scatter never clears the displacement
                            // threshold that confirmed this exit.
                            if (arMotionState == MotionState.STATIONARY) arMotionState = null
                            beginClassificationBoost()
                            refreshCadenceState()
                            updateLocationRequest()
                            // Broadcast the exit immediately instead of waiting out the
                            // remaining interval since the last pulse: a confirmed exit is
                            // a rare, high-signal relocation (two corroborating fixes past
                            // a 150m buffer), not the state flap reschedulePulse's
                            // no-immediate-broadcast rule exists for. Without this, a
                            // departure one minute after a scheduled pulse sat on the exit
                            // fix for almost the whole next stationary interval - geofence
                            // EXIT alerts and watchers' pins alike. The pulse itself is
                            // posted after the classification below, not here: that call can
                            // change the motion state, and its reschedulePulse cancels a
                            // pending post and clears forcePulse.
                            exitConfirmed = true
                            // Fall through: this corroborating fix is processed normally
                            // (with STATIONARY exited, the selector takes it via movement).
                        }
                        else -> {} // HELD / TIGHTENED: process the fix normally.
                    }
                }
                announceArrivals(loc)
                // Classification (and the prev-fix baseline estimateSpeed advances) runs
                // on every accepted fix, independent of which fix is chosen to report.
                val speed = estimateSpeed(loc)
                // Report the sharpest still-current fix in the window, not merely the
                // latest: the selected fix's whole payload moves together so history and
                // peers never see a coarse position stamped with a sharp fix's speed.
                // While stationary the selector's age backstop is disabled, otherwise the
                // low-power poll cadence out-ages every held fix and the coarse network
                // fixes would wobble the resting pin (and could push lastAccuracy past
                // the send gate, silencing heartbeats for the whole stay).
                val stationaryHold = currentMotionState == MotionState.STATIONARY
                val selected = fixSelector.select(loc.latitude, loc.longitude, loc.accuracy, loc.elapsedRealtimeNanos, stationaryHold)
                // A held, less accurate fix near the stationary anchor is still
                // evidence the stream works. A repeated old timestamp is not.
                if (selected || (stationaryHold && !awaitingFreshFix)) {
                    streamHealth.observed(loc.elapsedRealtimeNanos / 1_000_000L, SystemClock.elapsedRealtime())
                }
                if (selected) {
                    lastLat = loc.latitude
                    lastLng = loc.longitude
                    lastAccuracy = loc.accuracy
                    // Capture metadata travels with the selected fix, so a stored reading's
                    // fix age and provider describe the position it actually carries rather
                    // than whichever provider delivered last.
                    lastFixCapturedAtMs = loc.time
                    lastFixProvider = loc.provider ?: ""
                    lastFixElapsedNanos = loc.elapsedRealtimeNanos
                    lastBearing = if (loc.hasBearing()) loc.bearing else 0f
                    // GPS altitude is often missing (indoors, cold fix); keep the last known
                    // reading rather than flicker to a misleading 0 m / sea level.
                    if (loc.hasAltitude()) lastAltitude = loc.altitude
                    lastSpeed = speed ?: 0f
                } else {
                    diagnostics.onSelectorHeld()
                }
                // Trip/driving classification deliberately sees the reading even when the
                // sharing gate will later reject it: speed is evidence about motion, not a
                // position to publish. onMotionSample keeps its multi-sample hysteresis, so
                // no single reading (rejected or not) can flip the mode.
                speed?.let { onMotionSample(MotionMath.classify(it)) }
                // Post the confirmed-exit pulse only now, after the classification above:
                // leaving UNKNOWN always switches the state there, and the reschedulePulse
                // that follows cancels a pulse posted earlier in this callback. The pulse
                // also carries the reclassified motion label instead of UNKNOWN.
                if (exitConfirmed && isStarted) pulseNow()
                // Two cases need a pulse as soon as a usable fix exists: no heartbeat has
                // gone out yet (empty lastLocation cache at start, so the initial pulse
                // was skipped), or GPS just resumed after a schedule suspension and the
                // broadcast was held for a fresh fix. Gate on the accuracy of the fix
                // actually being reported (lastAccuracy, i.e. post-selector): a blocked
                // pulse would only be withheld again, re-triggering on every fix until
                // GPS sharpens. The fresh-fix hold only lifts when this fix actually became
                // the reported position: a fix the selector held back leaves the pre-gap
                // position in place, which must not be released as current.
                if (isStarted && (lastPulseElapsedMs == 0L || ((awaitingFreshFix || retryStalePulse) && selected)) &&
                    !sharingRejects(lastAccuracy)
                ) {
                    awaitingFreshFix = false
                    pulseNow()
                }
            }
        }
    }

    /**
     * Battery is also sampled once per pulse, but the pulse can be a full low-battery
     * interval away (30-120 min): without these events a device plugged in at 15% kept
     * crawling at the low-battery cadence for up to that long after charging past the
     * threshold, and a device draining fast between long stationary pulses kept
     * full-rate GPS running well below 20%. The receiver only does work when the
     * low-battery state actually flips.
     */
    private val batteryEventReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (!isStarted) return
            intervalManager.updateBattery(getBatteryLevel())
            val lowNow = intervalManager.isLowBattery()
            if (lowNow != wasLowBattery) {
                wasLowBattery = lowNow
                updateLocationRequest()
                reschedulePulse()
            }
            // Battery Saver changes the GPS power profile and slows live updates; the regular
            // cadence is never changed. The next live pulse picks the new interval up by itself.
            if (isPowerSaving() != wasPowerSaving) updateLocationRequest()
        }
    }

    /**
     * True while the system Battery Saver is on. The user has asked the whole device to
     * save power, so GPS gives up its high-accuracy modes and the stationary poll relaxes
     * to its backstop interval and live view slows down - but the heartbeat cadence and
     * every feature keep working. SOS is exempt, like the low-battery profile.
     */
    private fun isPowerSaving(): Boolean =
        !isSos && batterySaverEnabled()

    private fun batterySaverEnabled(): Boolean =
        getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    // Low-power (network) fixes often carry no speed, so fall back to
    // displacement over time; without this a stationary device that starts
    // driving could never leave the STATIONARY state.
    private fun estimateSpeed(loc: android.location.Location): Float? {
        val derived = if (prevFixElapsedNs > 0L) {
            val dtSec = (loc.elapsedRealtimeNanos - prevFixElapsedNs) / 1_000_000_000f
            // Cap the window at 240s: past that the previous fix is likely a doze gap or
            // a LocationFilter stale-accept (its threshold is 5 min), and dividing a large
            // displacement over such a gap would fabricate a one-off high speed.
            if (dtSec in 1f..240f) {
                val dist = FloatArray(1)
                android.location.Location.distanceBetween(
                    prevFixLat, prevFixLng, loc.latitude, loc.longitude, dist,
                )
                // Once moving, cap the accuracy subtraction so a coarse fix can't zero out
                // real speed and demote the state; while stationary/unknown keep the fully
                // conservative reading that rejects parked drift.
                val subtractCap = if (currentMotionState.isMoving()) {
                    MotionMath.MOVING_ACCURACY_SUBTRACT_CAP_M
                } else {
                    Float.MAX_VALUE
                }
                MotionMath.derivedSpeedMps(dist[0], dtSec, prevFixAccuracy + loc.accuracy, subtractCap)
            } else null
        } else null
        prevFixLat = loc.latitude
        prevFixLng = loc.longitude
        prevFixElapsedNs = loc.elapsedRealtimeNanos
        prevFixAccuracy = loc.accuracy
        return if (loc.hasSpeed()) loc.speed else derived
    }

    /**
     * True when the AR reading is old enough that a missed transition is plausible
     * (e.g. the STILL after parking never arrived). See [MotionFusion.AR_STALE_MS]
     * for how staleness changes the fusion rules.
     */
    private fun arIsStale(): Boolean =
        arMotionState != null &&
            SystemClock.elapsedRealtime() - arMotionStateAtMs > MotionFusion.AR_STALE_MS

    /**
     * State that drives pulse cadence and GPS power: the GPS classifier fused with the
     * latest Activity Recognition reading (see [MotionFusion.fuseForInterval]). Recomputed
     * wherever either input changes so a stale GPS DRIVING doesn't keep the radio hot while
     * AR reports the user is on foot.
     */
    private fun effectiveIntervalState(): MotionState =
        MotionFusion.fuseForInterval(currentMotionState, arMotionState, arIsStale())

    /**
     * True when the motion sensors positively agree the device is at rest. AR reports on
     * transitions only, so its latest STILL stays valid however old it is: leaving would
     * have produced a new transition. Requiring an actual reading (not just the permission)
     * proves the AR feed is alive on this device before GPS is allowed to lean on it.
     */
    private fun arConfirmsStill(): Boolean = arMotionState == MotionState.STATIONARY

    /** True while Activity Recognition is registered and has delivered a reading, proving
     *  its feed works on this device, so it can be trusted to report a change of motion. */
    private fun arFeedLive(): Boolean = activityRecognitionRegistered && arMotionState != null

    /** True while Activity Recognition's latest reading is "in a vehicle", so it will report
     *  the end of the drive itself. A STILL at a red light or on parking ends it. */
    private fun arConfirmsDriving(): Boolean = arFeedLive() && arMotionState == MotionState.DRIVING

    /** Whether the AR inputs to [buildLocationRequest] changed since it last ran. */
    private fun arRequestInputsChanged(): Boolean =
        arConfirmsStill() != appliedArConfirmsStill || arFeedLive() != appliedArFeedLive ||
            arConfirmsDriving() != appliedArConfirmsDriving

    /**
     * Recompute the cadence state and, when it changed, push it into the interval
     * manager. Returns whether it changed so callers can decide to rebuild the
     * location request / pulse schedule. Called from every GPS/AR event AND once per
     * pulse: the cadence can change with no new event at all when the AR reading
     * crosses [MotionFusion.AR_STALE_MS] - without the per-pulse call, a missed AR
     * STILL would keep a parked device on the driving profile forever.
     */
    private fun refreshCadenceState(): Boolean {
        val cadence = effectiveIntervalState()
        if (cadence == appliedCadenceState) return false
        if (cadence == MotionState.STATIONARY) stationarySinceMs = SystemClock.elapsedRealtime()
        appliedCadenceState = cadence
        intervalManager.updateMotionState(cadence)
        return true
    }

    // Require consecutive fixes to agree before switching state (see
    // MotionMath.samplesRequiredToSwitch), so a single noisy GPS speed sample
    // doesn't churn the location request and pulse schedule.
    private fun onMotionSample(newState: MotionState) {
        if (newState == currentMotionState) {
            candidateMotionCount = 0
            return
        }
        if (newState == candidateMotionState) {
            candidateMotionCount++
        } else {
            candidateMotionState = newState
            candidateMotionCount = 1
        }
        val required = MotionMath.samplesRequiredToSwitch(currentMotionState, newState)
        if (candidateMotionCount >= required || currentMotionState == MotionState.UNKNOWN) {
            val previous = currentMotionState
            currentMotionState = newState
            candidateMotionCount = 0
            diagnostics.onMotionStateChange()
            if (newState == MotionState.STATIONARY) {
                stationaryExit.setAnchor(lastLat, lastLng, lastAccuracy)
                // Just settled: hold high accuracy briefly so a sharp fix can anchor the
                // resting pin (and tighten the exit anchor) before GPS drops to low power.
                beginStationaryAnchorBoost()
            }
            // Just started moving from a settled state: boost GPS so the classifier can
            // reach the correct moving state (esp. DRIVING) on clean fixes.
            if (newState.isMoving() && !previous.isMoving()) beginClassificationBoost()
            refreshCadenceState()
            // Unconditional even when the fused cadence didn't change: the boost windows
            // armed above alter the request independently of the cadence state.
            updateLocationRequest()
            reschedulePulse()
            // Arriving is a one-off moving -> STATIONARY transition, and the fix that just
            // settled the state is a usable destination position. Peers' geofence ENTER
            // alerts are evaluated only on a received heartbeat, so without this they wait
            // out the new stationary cadence (15 min by default) after the stop. Keep this
            // after reschedulePulse(): pulseNow re-posts the runnable and must win. Repeated
            // STATIONARY samples return early above, so an already-settled device adds no
            // extra heartbeat. The AR fast path may have already reported this same stop,
            // in which case a second heartbeat here would be pure duplication.
            if (ArrivalPulse.shouldPulse(previous, newState)) {
                val reported = arrivalPulseSentAt
                val alreadyReported = reported != null && ArrivalPulse.isSameStop(
                    distanceM = GeoMath.haversineMetres(reported.lat, reported.lng, lastLat, lastLng),
                    reportedAccuracyM = reported.accuracyM,
                    settleAccuracyM = lastAccuracy,
                )
                if (!alreadyReported) {
                    gpsArrivalPulsePending = true
                    pulseNow()
                }
                arrivalPulseSentAt = null
            } else if (newState.isMoving()) {
                arrivalPulseSentAt = null
            }
        }
    }

    /**
     * Arm the high-accuracy GPS window for [CLASSIFY_BOOST_MS] and schedule a re-request
     * so it falls back to the settled state's power profile once the window elapses.
     * Called when the device leaves a settled place, where the coarse stationary-grade
     * fixes would otherwise underclassify the new motion. The caller is expected to
     * refresh the location request (via the [updateLocationRequest] it already issues on
     * a state change) so the boost takes effect immediately.
     *
     * A single settled exit can reach here several times - from the exit-candidate
     * hold, from the confirmed exit (STATIONARY -> UNKNOWN), then from the fix that
     * latches UNKNOWN -> moving. An already-running window is left as-is rather than
     * re-armed, so the total boost never exceeds [CLASSIFY_BOOST_MS] from the first
     * trigger.
     */
    private fun beginClassificationBoost() {
        val now = SystemClock.elapsedRealtime()
        if (now < classificationBoostUntilMs) return
        classificationBoostUntilMs = now + CLASSIFY_BOOST_MS
        diagnostics.onClassificationBoost()
        handler.removeCallbacks(locationBoostDowngrade)
        handler.postDelayed(locationBoostDowngrade, CLASSIFY_BOOST_MS)
    }

    private val locationBoostDowngrade = Runnable {
        // Boost window elapsed; re-request so GPS returns to the current state's profile.
        if (isStarted) updateLocationRequest()
    }

    /**
     * Arm the post-settle high-accuracy window for [STATIONARY_ANCHOR_BOOST_MS] and
     * schedule a re-request that relaxes GPS back to the stationary profile once it
     * elapses. Unlike [beginClassificationBoost] this fires *while* STATIONARY, so
     * [buildLocationRequest] gives it its own branch. Each genuine settle re-arms the
     * window from scratch; the caller refreshes the request so the boost takes effect at
     * once. The caller already re-requests on the state change, and the FixSelector plus
     * the exit-anchor tighten logic pick up the sharper fixes the window produces.
     */
    private fun beginStationaryAnchorBoost() {
        stationaryAnchorBoostUntilMs = SystemClock.elapsedRealtime() + STATIONARY_ANCHOR_BOOST_MS
        diagnostics.onAnchorBoost()
        handler.removeCallbacks(stationaryAnchorDowngrade)
        handler.postDelayed(stationaryAnchorDowngrade, STATIONARY_ANCHOR_BOOST_MS)
    }

    private val stationaryPollRelax = Runnable {
        // The device has been settled long enough for the GPS-only stationary poll to relax.
        if (isStarted) updateLocationRequest()
    }

    private val stationaryAnchorDowngrade = Runnable {
        // Anchor window elapsed; re-request so stationary GPS relaxes to low power.
        if (isStarted) updateLocationRequest()
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            // Backstop against posts that land after onDestroy (which clears pending
            // callbacks before this could be re-posted): without it one stale post
            // re-arms the self-rescheduling loop in a destroyed service.
            if (!isStarted) return
            // Consumed by every run, so a forced pulse that ends early can't leak the flag.
            val forced = forcePulse
            forcePulse = false
            // Consumed by every run, like forcePulse: only the attempt started for the AR
            // arrival is allowed to mark the stop as reported.
            val arrivalPulse = arrivalPulsePending
            arrivalPulsePending = false
            val gpsArrivalPulse = gpsArrivalPulsePending
            gpsArrivalPulsePending = false

            // Re-sample the inputs that can go stale with no event of their own, BEFORE
            // any early return: battery (previously only sampled deep inside a successful
            // broadcast, so a blocked heartbeat could leave full-rate GPS running at 5%,
            // and recovery after charging waited a whole low-battery interval) and the
            // fused cadence state (an AR reading crossing its staleness threshold changes
            // the cadence with no new GPS/AR event - see refreshCadenceState).
            val batteryNow = getBatteryLevel()
            intervalManager.updateBattery(batteryNow)
            val lowNow = intervalManager.isLowBattery()
            var requestStale = refreshCadenceState()
            if (lowNow != wasLowBattery) {
                wasLowBattery = lowNow
                requestStale = true
            }
            val powerSaveNow = isPowerSaving()
            if (powerSaveNow != wasPowerSaving) requestStale = true
            // Live-view mode ends silently when the last viewer's lease lapses (no event
            // arrives to signal it), so detect the transition here and rebuild the GPS
            // request - otherwise the fast/high-accuracy profile would linger after the
            // last watcher left. The start transition is handled by ACTION_LIVE_VIEW.
            val liveNow = intervalManager.isLiveViewActive(currentSettings.allowLiveBoost)
            if (liveNow != wasLiveView) {
                wasLiveView = liveNow
                requestStale = true
            }

            // One diagnostic line per pulse (minutes apart, negligible volume): the
            // current pipeline state plus counters since the previous pulse, so the
            // tunables can be calibrated from a plain logcat capture.
            Log.i(
                TAG,
                "Pulse: gps=$currentMotionState cadence=$appliedCadenceState " +
                    "ar=${arMotionState?.name ?: "none"}${if (arIsStale()) "(stale)" else ""} " +
                    "sos=$isSos battery=$batteryNow low=$lowNow saver=$powerSaveNow acc=${lastAccuracy}m " +
                    diagnostics.summarizeAndReset(),
            )

            if (!sharingWindowOpen()) {
                Log.d(TAG, "Heartbeat suppressed: outside global schedule. Suspending GPS.")
                // Stop GPS to save battery during off-hours, then sleep until the window
                // actually opens instead of re-checking at the motion cadence: the rules
                // are fully known, so pulsing every few minutes all night (each pulse a
                // wakeup, some an exact alarm) buys nothing. Rule edits mid-sleep are
                // handled by the settings collector, and a DST shift is self-correcting -
                // the woken pulse re-checks and re-sleeps on the recomputed gap.
                suspendLocationUpdatesForSchedule()
                val (dayIndex, minute) = SharingSchedule.nowDayMinute()
                val minutesUntilOpen = SharingSchedule.minutesUntilNextActive(
                    currentSettings.globalScheduleRules, dayIndex, minute
                )
                val delay = minutesUntilOpen?.let { (it * 60_000L).coerceAtLeast(60_000L) }
                    ?: NEVER_ACTIVE_RECHECK_MS
                handler.postDelayed(this, delay)
                armDozeBackstop(delay)
                return
            }

            // GPS was stopped while off-schedule (restarting it arms the fresh-fix hold),
            // or its profile inputs changed above; rebuild the request either way.
            if (gpsSuspendedBySchedule || requestStale) updateLocationRequest()
            // The handler clock stops in deep sleep. Check elapsed time on alarm wakes too.
            if (streamHealth.delayMs(SystemClock.elapsedRealtime()) == 0L) checkLocationStream()

            // Keep normal heartbeats on the user's cadence. While a contact watches live the
            // loop runs every few seconds, so the pulse that finds the last lease lapsed lands
            // well inside the cadence interval; broadcasting it would send every contact (and
            // history) an extra off-cadence heartbeat each time someone stops watching. Wait
            // out the remainder instead. Deliberate early pulses (pulseNow) are exempt.
            if (!forced && !isSos && !liveNow) {
                val remaining = remainingCadenceMs(
                    lastAttemptElapsedMs, SystemClock.elapsedRealtime(),
                    intervalManager.cadenceIntervalMillis(currentSettings)
                )
                if (remaining > CADENCE_EARLY_TOLERANCE_MS) {
                    handler.postDelayed(this, remaining)
                    armDozeBackstop(remaining)
                    return
                }
            }

            // The attempt always runs, even during the fresh-fix hold: a rejected reading
            // still has to be recorded, or a poor provider could leave another silent gap.
            // The hold only suppresses the broadcast (inside broadcastHeartbeat).
            // The cadence follows the last ATTEMPT: broadcastHeartbeat returns true for a
            // rejected attempt that carries a position too, so a run of rejections can never
            // leave the loop waiting on a success that does not come. Only an attempt with no
            // position at all returns false, so the first fix still pulses immediately.
            // An arrival pulse (either path) is a cadence pulse even while a contact watches
            // live: otherwise it would reach only the watchers, and every other contact's
            // geofence ENTER would wait for the next cadence pulse - the delay it exists
            // to remove.
            if (broadcastHeartbeat(
                    arrivalPulse = arrivalPulse,
                    forceCadence = arrivalPulse || gpsArrivalPulse || (retryStalePulse && forced),
                )
            ) {
                lastPulseElapsedMs = SystemClock.elapsedRealtime()
            }

            val baseInterval = intervalManager.getIntervalMillis(currentSettings).coerceAtLeast(5000L)
            val interval = AttemptCadence.nextDelayMs(baseInterval, consecutiveRejections)
            handler.postDelayed(this, interval)
            armDozeBackstop(interval)
        }
    }

    /**
     * Doze defers both handler callbacks and low-power location fixes, so a phone
     * left untouched can stretch pins far past the stationary interval (and trip
     * peers' missed-heartbeat alerts). This alarm punches through idle and re-runs
     * the pulse check; it is a backstop, not the scheduler - the slack means the
     * handler wins whenever the device is awake, making the check a no-op. It also
     * revives the service if it died: alarm delivery grants the temporary allowlist
     * that permits the foreground-service start.
     */
    private fun armDozeBackstop(pulseDelayMs: Long) {
        try {
            val slack = if (isSos) 0L else PULSE_BACKSTOP_SLACK_MS
            val triggerAt = SystemClock.elapsedRealtime() + backstopDelayMs(pulseDelayMs, isSos) + slack
            if (!backstopNeedsRearm(armedBackstopAtMs, triggerAt, isSos)) return
            val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
            val lowBattery = intervalManager.isLowBattery()
            // Exact when permitted: on Android 12+ only exact-alarm delivery grants the
            // temporary allowlist that allows the revive-if-died foreground-service
            // start; an inexact alarm still reaches the running service but its
            // allowlist forbids the FGS start, so the revival would be silently
            // dropped. Inexact remains the fallback for the pulse-catch-up case.
            // When battery is low, we prefer inexact alarms to save power unless SOS is active.
            val useExact = !lowBattery || isSos
            val pi = pulseCheckIntent()
            if (useExact && (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms())) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi
                )
            }
            armedBackstopAtMs = triggerAt
        } catch (e: Exception) {
            Log.w(TAG, "Failed to arm doze backstop alarm", e)
        }
    }

    private fun pulseCheckIntent(): PendingIntent {
        val intent = Intent(this, HeartbeatService::class.java).apply {
            setPackage(packageName)
            action = ACTION_PULSE_CHECK
        }
        return PendingIntent.getForegroundService(
            this, 0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /**
     * A Service does not inherit AppCompat's per-app locale on Android 8-12, and the
     * foreground notification and its channel are built from this context.
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.locapeer.util.AppLocale.wrap(newBase))
    }

    /** Follows a language picked while the service runs (Android 8-12; see [com.locapeer.util.AppLocale]). */
    override fun getResources(): android.content.res.Resources =
        com.locapeer.util.AppLocale.resourcesOverride() ?: super.getResources()

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        fusedLocation = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
        // A language change rebuilds the channel name and the ongoing notification's text.
        lifecycleScope.launch {
            com.locapeer.util.AppLocale.changes.drop(1).collect {
                createNotificationChannel()
                if (isStarted) updateServiceNotification()
            }
        }
        // Charger and battery-threshold events, so the low-battery profile engages and
        // releases promptly instead of waiting for the next (possibly distant) pulse.
        ContextCompat.registerReceiver(
            this,
            batteryEventReceiver,
            android.content.IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        lifecycleScope.launch {
            prefs.settings.collect { settings ->
                val previous = currentSettings
                currentSettings = settings
                // Until startup has loaded settings and restored a persisted SOS, a change seen
                // here can't be judged: "sharing is off" would otherwise stop an SOS that is
                // about to be restored. Startup applies the settings it loads itself.
                if (!isStarted || !startupComplete) return@collect

                var needsRequestUpdate = false
                var needsReschedule = false

                if (!settings.heartbeatEnabled && previous.heartbeatEnabled && !isSos) {
                    stopSelf()
                    return@collect
                }
                if (settings.globalScheduleRules != previous.globalScheduleRules ||
                    settings.heartbeatEnabled != previous.heartbeatEnabled ||
                    supervisionOverridesSchedule(settings) != supervisionOverridesSchedule(previous)
                ) {
                    needsRequestUpdate = true
                    needsReschedule = true
                }
                if (settings.allowLiveBoost != previous.allowLiveBoost ||
                    settings.liveUpdateIntervalSeconds != previous.liveUpdateIntervalSeconds
                ) {
                    needsRequestUpdate = true
                    needsReschedule = true
                }
                if (intervalManager.getIntervalMillis(settings) != intervalManager.getIntervalMillis(previous)) {
                    needsReschedule = true
                    // The low-battery GPS poll follows the low-battery interval.
                    if (intervalManager.isLowBattery()) needsRequestUpdate = true
                }
                // The driving GPS poll follows the driving interval.
                if (settings.drivingIntervalMinutes != previous.drivingIntervalMinutes) needsRequestUpdate = true

                if (needsRequestUpdate) updateLocationRequest()
                if (needsReschedule) reschedulePulse()
            }
        }
        lifecycleScope.launch {
            // Track running temporary shares: starting one off-schedule must wake the service
            // (it may be asleep until the schedule opens), and the end time drives the window.
            combine(peerDao.getPeersReceivingMyLocation(), sharingConfigDao.observeAll()) { peers, configs ->
                val sendTo = peers.mapTo(HashSet()) { it.deviceId }
                configs.filter { it.peerDeviceId in sendTo && it.sharingEnabled }
                    .maxOfOrNull { it.temporaryShareEndsAtEpochSeconds ?: 0L } ?: 0L
            }.distinctUntilChanged().collect { endsAt ->
                val wasRunning = tempShareRunning()
                tempShareEndsAtSec = endsAt
                if (isStarted && tempShareRunning() != wasRunning) {
                    updateLocationRequest()
                    reschedulePulse()
                }
            }
        }
        lifecycleScope.launch {
            // Room re-emits on every peers-table write; only reschedule when the
            // recipient list itself changed.
            peerDao.getPeersReceivingMyLocation().distinctUntilChanged().collect {
                if (isStarted) reschedulePulse()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Ensure service is in foreground immediately to prevent "Unable to start service" crashes on Android 8.0+
        // We call this BEFORE super.onStartCommand to be as fast as possible.
        val foreground = startForegroundAndBroadcast()

        super.onStartCommand(intent, flags, startId)
        // Could not go foreground: the service has already stopped itself, so don't act on
        // the command (an SOS or live-view request would otherwise run without a service).
        if (!foreground) {
            sosManager.onServiceSosChanged(false)
            return START_NOT_STICKY
        }
        
        when (intent?.action) {
            ACTION_SOS_ON -> {
                Log.i(TAG, "SOS Mode ACTIVATED")
                sosCommandReceived = true
                isSos = true
                intervalManager.setSosMode(enabled = true)
                sosManager.onServiceSosChanged(true)
                updateLocationRequest()
                updateServiceNotification()
                // Force an immediate location fetch if we don't have one, then pulse
                if (lastLat == 0.0 && lastLng == 0.0) {
                    forceLocationFetchThenPulse()
                } else {
                    pulseNow()
                }
            }
            ACTION_SOS_OFF -> {
                Log.i(TAG, "SOS Mode DEACTIVATED")
                sosCommandReceived = true
                isSos = false
                intervalManager.setSosMode(enabled = false)
                sosManager.onServiceSosChanged(false)
                // SOS starts the service even with location sharing switched off; once it
                // ends, the service must not keep sharing on its own.
                lifecycleScope.launch {
                    val sharingOn = try {
                        prefs.settings.first().heartbeatEnabled
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to read settings after SOS", e); currentSettings.heartbeatEnabled
                    }
                    if (!sharingOn && !isSos) {
                        Log.i(TAG, "Location sharing is off: stopping after SOS")
                        stopSelf()
                        return@launch
                    }
                    updateLocationRequest()
                    updateServiceNotification()
                    reschedulePulse()
                }
            }
            ACTION_STOP -> {
                sosCommandReceived = true
                isSos = false
                intervalManager.setSosMode(enabled = false)
                sosManager.onServiceSosChanged(false)
                stopSelf()
                return START_NOT_STICKY
            }
            // Doze backstop fired: catch up if the handler was frozen past the
            // interval, otherwise this just re-arms the schedule.
            ACTION_PULSE_CHECK -> reschedulePulse()
            ACTION_LIVE_VIEW -> {
                // A viewer's lease just went active. Switch GPS to the fast/high-accuracy
                // live profile and pulse now instead of waiting out the current interval.
                if (isStarted) {
                    // Record the state the request is being rebuilt for, so the pulse this
                    // triggers doesn't see a "transition" and reboot GPS a second time
                    // (each reboot waits afresh for an accurate first fix).
                    wasLiveView = intervalManager.isLiveViewActive(currentSettings.allowLiveBoost)
                    updateLocationRequest()
                    reschedulePulse()
                }
            }
            ACTION_ACTIVITY_TRANSITION -> {
                if (!startupComplete && arGeneration == 0L && hasActivityRecognitionPermission()) {
                    // Only the latest ENTER describes the current activity.
                    startupTransition = intent
                } else {
                    handleActivityTransition(intent)
                }
            }
            ACTION_REFRESH_ACTIVITY_RECOGNITION -> refreshActivityRecognition()
        }
        return START_STICKY
    }

    /** Returns false when the service could not go foreground and has stopped itself. */
    @SuppressLint("MissingPermission")
    private fun startForegroundAndBroadcast(): Boolean {
        try {
            val notification = buildNotification()
            val hasFineLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarseLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasLocationPerm = hasFineLocation || hasCoarseLocation

            when {
                Build.VERSION.SDK_INT >= 34 -> { // UPSIDE_DOWN_CAKE (Android 14)
                    if (hasLocationPerm) {
                        // On Android 14+, FOREGROUND_SERVICE_LOCATION must be in manifest (checked at runtime too)
                        val hasFgsLocationPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.FOREGROUND_SERVICE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        if (hasFgsLocationPerm) {
                            startForeground(NOTIFICATION_ID_HEARTBEAT, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                        } else {
                            Log.e(TAG, "Missing FOREGROUND_SERVICE_LOCATION permission in manifest")
                            stopSelf()
                            return false
                        }
                    } else {
                        Log.e(TAG, "Cannot start location FGS: runtime location permission missing")
                        stopSelf()
                        return false
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    startForeground(NOTIFICATION_ID_HEARTBEAT, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                }
                else -> {
                    startForeground(NOTIFICATION_ID_HEARTBEAT, notification)
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException: failed to start foreground service: ${e.message}")
            stopSelf()
            return false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service", e)
            stopSelf()
            return false
        }

        if (isStarted) return true
        isStarted = true

        lifecycleScope.launch {
            // Released on every exit (normal finish, the early stop, a throw, cancellation), so
            // the settings collector's startup gate can never stay closed for the service's life.
            try {
                try {
                    // Strict read: prefs.settings substitutes defaults (sharing ON) if the
                    // DataStore read fails, so a failure here must stop the service instead.
                    // AND both reads so a stale or defaulted ON can never override a stored OFF.
                    val heartbeatStored = prefs.heartbeatEnabledStrict()
                    val loaded = prefs.settings.first()
                    currentSettings = loaded.copy(
                        heartbeatEnabled = loaded.heartbeatEnabled && heartbeatStored
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Fail closed: starting location sharing because settings could not be read
                    // would leak location the user had switched off.
                    Log.e(TAG, "Failed to load settings; refusing to start location sharing", e)
                    currentSettings = AppSettings(heartbeatEnabled = false)
                }
                // The service is sticky and restarts with a null intent after process
                // death, so an active SOS must be restored from the persisted flag.
                if (!sosCommandReceived && sosManager.shouldResumeSos(currentSettings.sosActive)) {
                    val hasRecipient = sharingConfigDao.getAll().any { it.isSosContact }
                    // Loading the contacts suspends. An explicit command may have arrived meanwhile.
                    if (!sosCommandReceived && isStarted) {
                        if (hasRecipient) {
                            isSos = true
                            intervalManager.setSosMode(enabled = true)
                            sosManager.onServiceSosChanged(true)
                            updateLocationRequest()
                            updateServiceNotification()
                        } else {
                            Log.w(TAG, "Persisted SOS state disabled: no SOS contacts configured")
                            sosManager.onServiceSosChanged(false)
                        }
                    }
                }
                // A sticky restart (or a stale start) with sharing off and no SOS has nothing to do.
                if (!currentSettings.heartbeatEnabled && !isSos) {
                    Log.i(TAG, "Location sharing is off and SOS is not active: stopping")
                    stopSelf()
                    return@launch
                }
                // Start GPS and activity recognition only now that the real settings are loaded:
                // with the defaults (sharing on, no schedule) a sticky restart with sharing off
                // would briefly switch GPS on before stopping.
                if (ContextCompat.checkSelfPermission(this@HeartbeatService, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this@HeartbeatService, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    updateLocationRequest()
                } else {
                    Log.e(TAG, "Cannot start location updates: permission missing")
                }
                startActivityRecognition()
                startupTransition?.let { handleActivityTransition(it) }
                startupTransition = null
                relayClient.connect()
                // Pre-seed location from the OS cache so the very first heartbeat isn't dropped
                // by the lastLat/lastLng == 0.0 guard before the location callback has a chance to fire.
                kotlinx.coroutines.withTimeoutOrNull(5_000L) { seedLocationFromLastKnown() }
                reschedulePulse()
            } finally {
                startupTransition = null
                startupComplete = true
            }
            // Sharing switched off while startup was loading: the settings collector skipped
            // that change behind its startup gate, so apply it now (an SOS keeps running).
            if (isStarted && !currentSettings.heartbeatEnabled && !isSos) {
                Log.i(TAG, "Location sharing was switched off during startup: stopping")
                stopSelf()
            }
        }
        return true
    }

    private fun buildLocationRequest(): LocationRequest {
        // Below 20% battery the heartbeat cadence already stretches to the
        // low-battery interval; keeping full-rate GPS running would defeat it.
        val lowBattery = !isSos && intervalManager.isLowBattery()
        // A contact has our pin selected: sample fast and accurate so the live pulses
        // carry a genuinely fresh fix. Deliberately below SOS priority and, like the boost
        // windows, never overrides low battery.
        val liveView = !isSos && !lowBattery && intervalManager.isLiveViewActive(currentSettings.allowLiveBoost)
        // A brief high-accuracy window right after leaving a settled place, so the
        // classifier reaches the right moving state before GPS relaxes. Never overrides
        // low battery (which must stay frugal). Moot while stationary, EXCEPT when an
        // exit candidate is pending corroboration: the state is then still STATIONARY
        // by design (the candidate fix was withheld), but the corroborating fix must
        // arrive at boost cadence, not at the slow stationary poll.
        val now = SystemClock.elapsedRealtime()
        val classifying = (currentMotionState != MotionState.STATIONARY || stationaryExit.hasPendingCandidate) &&
            now < classificationBoostUntilMs
        val boosting = !isSos && !lowBattery && (classifying || now < recoveryBoostUntilMs)
        // The power profile follows the fused cadence state, so AR reporting on-foot can
        // relax a stale GPS DRIVING off high accuracy. The boost window still keys off the
        // GPS classifier, since it exists to help that classifier reach the right state.
        val cadenceState = effectiveIntervalState()
        // The mirror of [boosting] for the settle direction: a short high-accuracy burst
        // *while* stationary to sharpen the resting anchor, then back to low power.
        val anchorBoosting = !isSos && !lowBattery &&
            cadenceState == MotionState.STATIONARY &&
            SystemClock.elapsedRealtime() < stationaryAnchorBoostUntilMs
        // System Battery Saver: no high-accuracy GPS outside SOS (see isPowerSaving).
        val batterySaver = batterySaverEnabled()
        val powerSaving = batterySaver && !isSos
        wasPowerSaving = powerSaving
        intervalManager.updatePowerSaving(powerSaving)
        val accuratePriority = accurateFixPriority(batterySaver, lowBattery, isSos)
        val priority = when {
            isSos -> accuratePriority
            lowBattery -> Priority.PRIORITY_LOW_POWER
            liveView -> accuratePriority
            boosting -> accuratePriority
            anchorBoosting -> accuratePriority
            cadenceState == MotionState.DRIVING -> accuratePriority
            cadenceState == MotionState.STATIONARY -> Priority.PRIORITY_LOW_POWER
            else -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
        }
        val pollIntervalMs = when {
            isSos -> 10_000L
            lowBattery -> lowBatteryPollMs(intervalManager.cadenceIntervalMillis(currentSettings))
            liveView -> intervalManager.liveIntervalMillis(currentSettings, maybeDeparting = boosting)
            // Sample fast during either boost so a usable fix actually lands inside the
            // window; both must precede the stationary branch, which otherwise waits
            // up to 2 minutes - the classification boost can now be live WHILE stationary, when
            // an exit candidate is pending its corroborating fix.
            anchorBoosting -> 15_000L
            boosting -> 15_000L
            // 30s for stationary: these are low-power (network-grade) fixes, so the
            // cost is small, and the poll interval is the floor under how fast a
            // departure from a settled place can even be *detected* - the exit
            // candidate needs a fix past the anchor threshold before it can be
            // corroborated (see StationaryExitDetector). At the previous 5-minute
            // poll a drive could be 5-10 minutes old before anyone was told.
            // When AR independently confirms the device is still, it covers departure
            // detection and the poll relaxes to a backstop (see STATIONARY_AR_STILL_POLL_MS).
            // Without AR the poll relaxes over a long stay (see stationaryPollMs).
            cadenceState == MotionState.STATIONARY ->
                stationaryPollMs(arConfirmsStill(), powerSaving, now - stationarySinceMs)
            cadenceState == MotionState.DRIVING ->
                drivingPollMs(intervalManager.cadenceIntervalMillis(currentSettings), arConfirmsDriving())
            else -> movingPollMs(cadenceState, arFeedLive())
        }
        val maxDelayMs = when {
            isSos || liveView || boosting || anchorBoosting -> 0L
            // The poll is already long; batching on top would leave the fix a pulse
            // carries up to two polls old.
            lowBattery -> pollIntervalMs
            // No extra batching on top of the relaxed AR-still poll, so a GPS-only
            // departure (AR missed the transition) is still seen within one poll.
            cadenceState == MotionState.STATIONARY && (arConfirmsStill() || powerSaving) -> pollIntervalMs
            // Batch the fast early polls, but never past the backstop poll, so a GPS-only
            // departure is still seen within two minutes however long the stay.
            cadenceState == MotionState.STATIONARY ->
                (pollIntervalMs * 2).coerceAtMost(STATIONARY_AR_STILL_POLL_MS)
            else -> pollIntervalMs
        }
        // Rebuild the request when the GPS-only stationary poll is due to relax next.
        handler.removeCallbacks(stationaryPollRelax)
        if (cadenceState == MotionState.STATIONARY && !arConfirmsStill() && !powerSaving &&
            !isSos && !lowBattery && !liveView && !boosting && !anchorBoosting
        ) {
            nextStationaryPollStepMs(now - stationarySinceMs)?.let { step ->
                handler.postDelayed(stationaryPollRelax, stationarySinceMs + step - now)
            }
        }
        appliedArConfirmsStill = arConfirmsStill()
        appliedArFeedLive = arFeedLive()
        appliedArConfirmsDriving = arConfirmsDriving()
        val maxFirstFixAgeMs = firstFixMaxAgeMs(appliedPriority, appliedPollMs, priority, pollIntervalMs)
        appliedPriority = priority
        appliedPollMs = pollIntervalMs
        return LocationRequest.Builder(priority, pollIntervalMs)
            .setMinUpdateIntervalMillis(pollIntervalMs / 2)
            .setMaxUpdateDelayMillis(maxDelayMs)
            // Hold briefly for a sharper first fix after each request reboot instead of
            // returning the first coarse one; the reboot happens on every state change.
            .setWaitForAccurateLocation(true)
            // Match the granted precision. The service supports approximate-only grants.
            .setGranularity(Granularity.GRANULARITY_PERMISSION_LEVEL)
            // A request reboot may otherwise replay a stale cached fix as the first
            // delivery; require a genuinely fresh one so pulses never ship an old point -
            // except when the new request only relaxes the old one (see firstFixMaxAgeMs).
            .setMaxUpdateAgeMillis(maxFirstFixAgeMs)
            .build()
    }

    private fun suspendLocationUpdatesForSchedule() {
        stopLocationWatchdog()
        // The stream stops: the next request starts over and demands a fresh first fix.
        appliedPollMs = 0L
        handler.removeCallbacks(stationaryPollRelax)
        gpsSuspendedBySchedule = true
        arrivalAnnouncer.reset()
        try {
            fusedLocation.removeLocationUpdates(locationCallback)
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun updateLocationRequest() {
        // If the global schedule is inactive, don't start location updates.
        // The heartbeatRunnable will re-check and resume them when the schedule re-opens.
        if (!sharingWindowOpen()) {
            Log.d(TAG, "updateLocationRequest suppressed: outside global schedule")
            suspendLocationUpdatesForSchedule()
            return
        }

        if (gpsSuspendedBySchedule) {
            // Resuming after an off-schedule suspension: the cached position predates
            // the window (GPS was off, the device may have moved). Hold broadcasts
            // until a live fix lands (cleared in the location callback) - except in
            // SOS, where a stale position still beats none.
            if (!isSos) awaitingFreshFix = true
            // The held fix predates the gap too: drop the selector's baseline so the first
            // live fix replaces it instead of being held against an old, sharper reading.
            fixSelector.reset()
            gpsSuspendedBySchedule = false
        }
        val locationRequest = buildLocationRequest()
        // The watchdog's silence window follows how far apart this request delivers fixes.
        val deliveryGapMs = maxOf(locationRequest.intervalMillis, locationRequest.maxUpdateDelayMillis)
        val request = streamHealth.requested(SystemClock.elapsedRealtime(), deliveryGapMs)
        scheduleLocationWatchdog()
        try {
            // Re-registering the same callback replaces its request. Removing it
            // first would leave a gap if the replacement failed.
            fusedLocation.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
                .addOnFailureListener { error -> onLocationRequestFailed(request, error) }
        } catch (e: Exception) {
            onLocationRequestFailed(request, e)
        }
    }

    private fun onLocationRequestFailed(request: Long, error: Exception) {
        if (!streamHealth.failed(request, SystemClock.elapsedRealtime())) return
        // The request never applied, so its retry must not count as a relaxation of it.
        appliedPollMs = 0L
        Log.w(TAG, "Location subscription failed. Retry scheduled.", error)
        scheduleLocationWatchdog()
        if (isDeadObject(error)) fusedLocation = LocationServices.getFusedLocationProviderClient(this)
    }

    private fun isDeadObject(e: Exception): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is android.os.DeadObjectException) return true
            cause = cause.cause
        }
        return false
    }

    /** True when Activity Recognition can be used: the runtime permission exists on
     *  Android 10+, and is a normal install-time permission (auto-granted) below that. */
    private fun hasActivityRecognitionPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    private fun transitionTarget() = Intent(this, HeartbeatService::class.java).apply {
        setPackage(packageName)
        action = ACTION_ACTIVITY_TRANSITION
    }

    // Play services fills in the transition extras. Only this explicit, non-exported
    // service is the target. Before Android 12 PendingIntents are mutable by default.
    private fun activityTransitionIntent(): PendingIntent = PendingIntent.getForegroundService(
        this, 1, transitionTarget(), activityTransitionFlags(Build.VERSION.SDK_INT)
    )

    @SuppressLint("MissingPermission")
    private fun retireLegacyTransitionIntent() {
        // Mutability is part of token identity. Look up the old token without creating one.
        val old = PendingIntent.getForegroundService(
            this, 1, transitionTarget(), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        try {
            ActivityRecognition.getClient(this).removeActivityTransitionUpdates(old)
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove legacy activity subscription", e)
        } finally {
            old.cancel()
        }
    }

    /**
     * Subscribe to Activity Recognition transitions so a sensor-based motion reading
     * corroborates the GPS classifier (see [MotionFusion]). Only ENTER transitions are
     * requested - the most recent one is the current activity. Gracefully no-ops when
     * the permission is absent; the service then simply runs GPS-only as before.
     */
    @SuppressLint("MissingPermission")
    private fun startActivityRecognition() {
        retireLegacyTransitionIntent()
        if (!hasActivityRecognitionPermission()) {
            Log.d(TAG, "Activity Recognition unavailable; motion labels use GPS only")
            return
        }
        // Already subscribed: a permission refresh must not queue the same request again.
        if (activityRecognitionRegistered) return
        val activityTypes: List<Int> = listOf(
            DetectedActivity.STILL,
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.IN_VEHICLE,
        )
        val transitions = ArrayList<ActivityTransition>()
        for (activityType in activityTypes) {
            transitions.add(
                ActivityTransition.Builder()
                    .setActivityType(activityType)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build()
            )
        }
        // Count an in-flight subscription too, so a revoke can invalidate it.
        val generation = ++arGeneration
        activityRecognitionRegistered = true
        try {
            ActivityRecognition.getClient(this)
                .requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), activityTransitionIntent())
                .addOnFailureListener {
                    if (generation == arGeneration) activityRecognitionRegistered = false
                    Log.w(TAG, "Failed to subscribe to activity transitions", it)
                }
        } catch (e: Exception) {
            activityRecognitionRegistered = false
            Log.w(TAG, "Activity Recognition subscription error", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopActivityRecognition() {
        // Always attempt removal, even if the permission is now missing: if the user
        // revoked ACTIVITY_RECOGNITION while updates were registered, guarding on the
        // permission here would leave the transition PendingIntent live and keep waking
        // the service. Removal needs no permission; SecurityException is caught below.
        arGeneration++
        startupTransition = null
        activityRecognitionRegistered = false
        arMotionState = null
        arMotionStateAtMs = 0L
        arArrivalPulse.cancel()
        if (isStarted) {
            val changed = refreshCadenceState()
            if (changed || appliedArConfirmsStill || appliedArFeedLive) updateLocationRequest()
            if (changed) reschedulePulse()
        }
        try {
            ActivityRecognition.getClient(this)
                .removeActivityTransitionUpdates(activityTransitionIntent())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove activity transition updates", e)
        }
    }

    /**
     * Re-check the Activity Recognition permission against the live subscription. Grants can
     * arrive after the service started (the permission screen, or the system app settings),
     * and registration otherwise only happens once in the start path - so without this a
     * later grant would leave both AR-fused motion labels and the AR arrival fast path off
     * until a restart. A revoked permission unsubscribes; an unchanged state is a no-op, so
     * the foreground refresh is cheap.
     */
    private fun refreshActivityRecognition() {
        if (!startupComplete) return // Startup reads the current permission before subscribing.
        when (arRegistrationAction(
            granted = hasActivityRecognitionPermission(),
            registered = activityRecognitionRegistered
        )) {
            ArRegistrationAction.REGISTER -> startActivityRecognition()
            ArRegistrationAction.UNREGISTER -> stopActivityRecognition()
            ArRegistrationAction.NONE -> Unit
        }
    }

    /** Apply the newest ENTER transition to [arMotionState]; ignore types with no
     *  usable motion signal so a stale-but-valid reading is never clobbered. */
    private fun handleActivityTransition(intent: Intent?) {
        if (!isStarted || !activityRecognitionRegistered || !hasActivityRecognitionPermission()) return
        if (intent == null || !ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        result.transitionEvents
            .lastOrNull { it.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER }
            ?.let { event ->
                MotionFusion.fromActivityType(event.activityType)?.let { mapped ->
                    val previousAr = arMotionState
                    arMotionState = mapped
                    // Every event refreshes the staleness clock, including a re-entry of
                    // the current state: a repeated reading is fresh evidence.
                    arMotionStateAtMs = SystemClock.elapsedRealtime()
                    Log.d(TAG, "Activity Recognition -> $mapped")
                    // A new reading can change the effective cadence state (e.g. AR now
                    // reports on-foot while GPS is a stale DRIVING), so re-apply it to the
                    // interval, the GPS power profile and the pulse schedule. A refreshed
                    // timestamp alone can also un-stale a reading, so recompute even when
                    // the mapped state itself is unchanged.
                    if (isStarted) {
                        // A moving reading means any arrival candidate is over (a red light
                        // resuming, a brief slow patch), and a later real arrival must be
                        // free to report itself.
                        if (mapped.isMoving()) arrivalPulseSentAt = null
                        // AR STILL after motion is the earliest reliable sign of an arrival.
                        // It is minutes ahead of the GPS classifier's 4-sample settle, so
                        // fetch one fresh fix now and let the fix corroborate the stop.
                        // Outside the sharing window GPS is deliberately off and nothing
                        // would be sent, so no high-accuracy fix is taken there either.
                        if (arArrivalPulse.onArTransition(previousAr, mapped, currentMotionState)) {
                            if (sharingWindowOpen() && !gpsSuspendedBySchedule) {
                                fetchFreshFixForArrival()
                            } else {
                                arArrivalPulse.cancel()
                            }
                        }
                        if (refreshCadenceState()) {
                            updateLocationRequest()
                            reschedulePulse()
                        } else if (arRequestInputsChanged()) {
                            // Same cadence, but the stationary GPS poll depends on whether AR
                            // confirms stillness (e.g. STILL arriving after GPS settled), and
                            // the on-foot poll on whether AR is live at all.
                            updateLocationRequest()
                        }
                    }
                }
            }
    }

    /** Fire a heartbeat now and restart the pulse schedule from this moment. */
    private fun pulseNow() {
        forcePulse = true
        handler.removeCallbacks(heartbeatRunnable)
        handler.post(heartbeatRunnable)
    }

    @SuppressLint("MissingPermission")
    private fun forceLocationFetchThenPulse() {
        // getCurrentLocation rather than lastLocation: the cache can be arbitrarily old
        // (or empty), and an SOS position stamped "now" from a days-old cached point is
        // actively misleading. The max-age bound serves an acceptably recent cached fix
        // instantly; otherwise a genuinely fresh high-accuracy fix is requested, with a
        // duration cap so the SOS pulse is never held long. Both listeners run on the
        // main thread and check isStarted so a callback landing after onDestroy can't
        // re-post the (self-rescheduling) heartbeat runnable into a destroyed service.
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(MAX_SEED_AGE_MS)
            .setDurationMillis(15_000L)
            .build()
        try {
            fusedLocation.getCurrentLocation(request, null).addOnSuccessListener { loc ->
                // The service stopped while the fix was on its way: sharing is off, so the fix
                // must not become the reported position or announce an arrival.
                if (!isStarted) return@addOnSuccessListener
                if (loc != null) {
                    // Same plausibility check as the live stream and the AR arrival fetch (see
                    // fetchFreshFixForArrival): this one-shot fix bypasses locationCallback, so
                    // without it an outlier becomes the SOS position every SOS contact sees and
                    // the stored own row, and the filter's baseline is not seeded from it. An
                    // emergency position is exempt from the *quality* gate (SOS reports a coarse
                    // fix), never from being a plausible place: a glitch kilometres away is
                    // worse than the position already reported. With no position yet the
                    // filter already accepts the first valid fix whatever its accuracy, so the
                    // only fix it rejects here is unusable data (out-of-range coordinates, a
                    // non-finite accuracy), which must not be published either. A real
                    // relocation is still admitted by the filter's jump-corroboration rule on
                    // the next fix.
                    if (locationFilter.accept(
                            loc.latitude, loc.longitude, loc.accuracy, loc.elapsedRealtimeNanos,
                        )
                    ) {
                        applyReportedFix(loc)
                        Log.d(TAG, "Force fetch successful")
                    } else {
                        Log.w(
                            TAG,
                            "Force fetch fix rejected as implausible: acc=${loc.accuracy}m, " +
                                "keeping the reported position",
                        )
                    }
                } else {
                    // Timed out with no fix; the 10s SOS live request keeps trying, and
                    // the first fix it lands triggers a pulse via the location callback.
                    Log.w(TAG, "Force fetch returned null location")
                }
                pulseNow()
            }.addOnFailureListener {
                Log.e(TAG, "Force fetch failed", it)
                if (isStarted) pulseNow()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Force fetch unavailable", e)
            if (isStarted) pulseNow()
        }
    }

    /**
     * Fast arrival path: Activity Recognition just reported STILL after motion, so fetch a
     * current fix before pulsing. A cached reading from the driving cadence could be tens
     * of seconds old - hundreds of metres behind at road speed - so the request forces a
     * new fix and caps how long the pulse waits. [ArArrivalPulse] rejects the arrival if the
     * device moved on while the fix was in flight, or if the fix itself still reports
     * motion (a red light that has just released).
     */
    @SuppressLint("MissingPermission")
    private fun fetchFreshFixForArrival() {
        val request = CurrentLocationRequest.Builder()
            .setPriority(accurateFixPriority(batterySaverEnabled(), intervalManager.isLowBattery(), isSos))
            .setMaxUpdateAgeMillis(ARRIVAL_FIX_MAX_AGE_MS)
            .setDurationMillis(ARRIVAL_FIX_TIMEOUT_MS)
            .build()
        try {
            fusedLocation.getCurrentLocation(request, null).addOnSuccessListener { loc ->
                if (loc == null) {
                    arArrivalPulse.onFixUnavailable()
                    return@addOnSuccessListener
                }
                if (!isStarted || !activityRecognitionRegistered || !hasActivityRecognitionPermission()) return@addOnSuccessListener
                val accepted = arArrivalPulse.onFreshFix(
                    speedMps = if (loc.hasSpeed()) loc.speed else null,
                    arState = arMotionState,
                    gpsState = currentMotionState
                )
                if (!accepted) {
                    Log.d(TAG, "Arrival pulse skipped: motion resumed or fix not at rest")
                    return@addOnSuccessListener
                }
                // This one-shot fix bypasses locationCallback, so it has to pass the same
                // plausibility filter before replacing the reported position: an outlier
                // with a resting speed would otherwise enter history and be broadcast to
                // peers, potentially firing a false geofence alert.
                if (!locationFilter.accept(
                        loc.latitude,
                        loc.longitude,
                        loc.accuracy,
                        loc.elapsedRealtimeNanos,
                    )
                ) {
                    Log.d(TAG, "Arrival pulse skipped: implausible fix")
                    return@addOnSuccessListener
                }
                // The fresh fix ends any post-schedule fresh-fix hold: it is exactly the
                // live position that hold was waiting for, and broadcastHeartbeat would
                // otherwise reject this pulse as stale.
                awaitingFreshFix = false
                // Report the fresh stop position, not the last driving fix the cadence
                // would have shipped.
                applyReportedFix(loc)
                if (isStarted) {
                    arrivalPulsePending = true
                    Log.d(TAG, "Arrival pulse: AR STILL confirmed by a fresh fix")
                    pulseNow()
                }
            }.addOnFailureListener {
                arArrivalPulse.onFixUnavailable()
                Log.w(TAG, "Arrival fix fetch failed", it)
            }
        } catch (e: Exception) {
            arArrivalPulse.onFixUnavailable()
            Log.w(TAG, "Arrival fix fetch unavailable", e)
        }
    }

    /**
     * Replace the reported position with a one-shot fix that bypassed the live stream (the
     * SOS force fetch, or the AR arrival pulse). Capture metadata moves with the position,
     * so neither a stored reading nor a broadcast mixes this fix with the previous one's
     * age, provider or speed.
     */
    private fun applyReportedFix(loc: Location) {
        lastLat = loc.latitude
        lastLng = loc.longitude
        lastAccuracy = loc.accuracy
        lastFixCapturedAtMs = loc.time
        lastFixProvider = loc.provider ?: ""
        lastFixElapsedNanos = loc.elapsedRealtimeNanos
        if (loc.hasSpeed()) lastSpeed = loc.speed
        if (loc.hasBearing()) lastBearing = loc.bearing
        if (loc.hasAltitude()) lastAltitude = loc.altitude
        // This forced position bypasses the selector; drop its baseline so the next live
        // fix is taken rather than held against a one-shot fetch.
        fixSelector.reset()
        announceArrivals(loc)
    }

    /**
     * Checks an accepted fix against the areas whose arrivals the user announces. Only while
     * location sharing is on and inside the overall schedule: SOS, a temporary share and
     * supervision keep GPS running outside it for their own recipients, not for these.
     */
    private fun announceArrivals(loc: Location) {
        if (currentSettings.heartbeatEnabled && SharingSchedule.isActive(currentSettings.globalScheduleRules)) {
            arrivalAnnouncer.onOwnFix(loc.latitude, loc.longitude, loc.accuracy, loc.elapsedRealtimeNanos)
        } else {
            arrivalAnnouncer.reset()
        }
    }

    /**
     * Recompute the pulse schedule against the current interval without sending an
     * early heartbeat: the next one fires once the interval has elapsed since the
     * last pulse. Firing immediately here caused extra history entries whenever the
     * motion state flapped or the peer list re-emitted while stationary.
     */
    private fun reschedulePulse() {
        handler.removeCallbacks(heartbeatRunnable)
        // This cancels any queued AR arrival pulse; drop its marker too, so it cannot
        // label a much later scheduled attempt as the arrival.
        arrivalPulsePending = false
        gpsArrivalPulsePending = false
        // Likewise a queued forced pulse: its "now" is gone with the post it was armed
        // for, and the runnable reads the flag at the start of *whatever* run happens
        // next, so leaving it set would make an unrelated later pulse skip the cadence
        // wait and go out early - the off-cadence heartbeat this method exists to avoid.
        forcePulse = false
        if (lastPulseElapsedMs == 0L) {
            handler.post(heartbeatRunnable)
            return
        }
        val baseInterval = intervalManager.getIntervalMillis(currentSettings).coerceAtLeast(5000L)
        val interval = AttemptCadence.nextDelayMs(baseInterval, consecutiveRejections)
        val elapsed = SystemClock.elapsedRealtime() - lastPulseElapsedMs
        val delay = (interval - elapsed).coerceAtLeast(0L)
        handler.postDelayed(heartbeatRunnable, delay)
        // Each PULSE_CHECK lands back in this method, so the alarm is never armed closer
        // than WATCHDOG_MIN_DELAY_MS outside an SOS (see backstopDelayMs): no short-interval
        // alarm chain.
        armDozeBackstop(delay)
    }

    /**
     * True when the sharing consumer would reject a fix of this accuracy right now. Used by
     * the location callback to decide whether a fresh fix can trigger an immediate pulse;
     * the stored verdict itself is decided in [broadcastHeartbeat] and kept either way.
     */
    private fun sharingRejects(accuracyM: Float): Boolean =
        !LocationQualityGate.evaluate(
            ReadingQuality(accuracyM, fixAgeSeconds = 0L, hasFix = true),
            SharingQuality.thresholds(currentSettings),
            bypass = isSos,
        ).accepted

    /**
     * Runs one ingest attempt. The reading is evaluated against the sharing thresholds,
     * always recorded on a cadence pulse (accepted or rejected), and only an accepted
     * reading is turned into a sharing payload. Returns true when the attempt was handled,
     * so the next pulse can be scheduled from the attempt rather than from the last success.
     * Returns false only when no position exists at all (see the return statement).
     */
    private fun broadcastHeartbeat(arrivalPulse: Boolean, forceCadence: Boolean): Boolean {
        // Read once: SOS can be switched while the rest of this attempt runs in the background.
        val isSos = this.isSos
        // Snapshot the reported fix once, on the main thread, before anything async:
        // the fields are individually @Volatile but written as a group by the location
        // callback, so reading them again later (especially from the crypto worker
        // below, which runs on Default while fixes keep landing on main) could mix
        // fields of two different fixes - or ship different positions to the local
        // history row and each recipient within one heartbeat.
        val fixLat = lastLat
        val fixLng = lastLng
        val fixAccuracy = lastAccuracy
        val fixSpeed = lastSpeed
        val fixBearing = lastBearing
        val fixAltitude = lastAltitude
        val fixCapturedAt = lastFixCapturedAtMs
        val fixProvider = lastFixProvider
        val fixElapsedNanos = lastFixElapsedNanos
        // Stored/broadcast label fuses the GPS classifier with the Activity Recognition
        // reading (staleness-aware); interval selection stays keyed off the cadence state.
        val motionStateLabel = MotionFusion.fuse(currentMotionState, arMotionState, arIsStale()).name

        // When this attempt happened, and how old the fix it carries already was. Both are
        // snapshotted here so the stored row and the log describe the same reading.
        val attemptTimeMs = System.currentTimeMillis()
        val hasFix = fixLat != 0.0 || fixLng != 0.0
        // Measured on the monotonic clock: a wall clock set hours off would otherwise make
        // every fix look stale. The wall-clock difference is only a fallback for a fix that
        // carries no elapsed-realtime stamp.
        val fixAgeSeconds = when {
            !hasFix -> 0L
            fixElapsedNanos > 0L ->
                ((SystemClock.elapsedRealtimeNanos() - fixElapsedNanos) / 1_000_000_000L).coerceAtLeast(0L)
            fixCapturedAt > 0L -> ((attemptTimeMs - fixCapturedAt) / 1000L).coerceAtLeast(0L)
            else -> 0L
        }
        val permissionGranted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        // Low-battery profile transitions are handled by the pulse runnable and the
        // battery event receiver; here the level is only read for the payload.
        val battery = getBatteryLevel()

        // Live-view pulses (every few seconds while a contact has our pin selected) are for the
        // watching contacts' live pins only. A pulse is a "cadence pulse" when the user's
        // configured interval has elapsed since the last one: only those are written to local
        // history and sent to contacts who are NOT watching, so a watched drive costs one
        // send per watcher per live pulse instead of one per contact, and history keeps one
        // point per driving interval. SOS always goes to everyone and always records.
        // Decided here, on the main thread, alongside the other snapshots.
        val nowElapsed = SystemClock.elapsedRealtime()
        val livePulse = !isSos && intervalManager.isLiveViewActive(currentSettings.allowLiveBoost)
        val cadencePulse = forceCadence || !livePulse || lastAttemptElapsedMs == 0L ||
            nowElapsed - lastAttemptElapsedMs >= intervalManager.cadenceIntervalMillis(currentSettings)
        if (cadencePulse) lastAttemptElapsedMs = nowElapsed
        val liveViewers: Set<String> = if (livePulse) intervalManager.liveViewers() else emptySet()

        // Quality is data: evaluate each consumer's policy, but never use the verdict to
        // throw the reading away. SOS bypasses the gate, as it always has.
        val sharingThresholds = SharingQuality.thresholds(currentSettings)
        // While stationary the FixSelector deliberately holds the last sharp fix instead of
        // wobbling to each coarse poll, so that position can be old without becoming wrong:
        // the device provably has not moved. Age is still recorded on the reading; only the
        // staleness gate is lifted for this attempt. A moving device has no such excuse.
        val gateThresholds = if (currentMotionState == MotionState.STATIONARY) {
            sharingThresholds.copy(maxFixAgeSeconds = 0)
        } else {
            sharingThresholds
        }
        val gateVerdict = LocationQualityGate.evaluate(
            ReadingQuality(fixAccuracy, fixAgeSeconds, hasFix, permissionGranted),
            gateThresholds,
            bypass = isSos,
        )
        // During the fresh-fix hold the cached position predates the schedule window. It is
        // never broadcast, so it must not be stored as accepted either: an accepted row would
        // become the own pin and the newest history point, stamped now, at an old position.
        val verdict = if (gateVerdict.accepted && !isSos && awaitingFreshFix) {
            QualityVerdict(ReadingStatus.REJECTED, RejectReason.STALE)
        } else {
            gateVerdict
        }
        if (cadencePulse) {
            retryStalePulse = verdict.rejectReason == RejectReason.STALE
            if (verdict.accepted) consecutiveRejections = 0 else consecutiveRejections++
        }
        // The AR fast path suppresses the later GPS moving -> STATIONARY pulse only once
        // its own reading is actually shareable. A fix over the accuracy limit is stored
        // as rejected here and never sent, so the GPS transition must stay free to pulse
        // for the same stop instead of leaving watchers on the stationary cadence.
        if (arrivalPulse && verdict.accepted && hasFix) {
            arrivalPulseSentAt = ReportedStop(fixLat, fixLng, fixAccuracy)
        }
        // One line per attempt, accepted or rejected, including the reason. The old code
        // was silent on rejection, which is why a six-reading gap took a manual
        // investigation to explain.
        Log.i(
            TAG,
            "Reading attempt: status=${verdict.status.dbValue} " +
                "reason=${verdict.rejectReason?.code ?: "none"} accuracy=${fixAccuracy}m " +
                "fixAge=${fixAgeSeconds}s source=${fixProvider.ifBlank { "unknown" }} " +
                "cadence=$cadencePulse live=$livePulse sos=$isSos",
        )
        val captureOffsetMinutes = TimeZone.getDefault()
            .getOffset(if (fixCapturedAt > 0L) fixCapturedAt else attemptTimeMs) / 60_000

        lifecycleScope.launch {
            try {
                val (_, pubHex) = keyManager.ensureKeypair()
                // Decoded once per pulse rather than once per recipient.
                val settings = prefs.settings.first()

                val nowMs = attemptTimeMs
                // Every contact - watching or not - is told the normal cadence. Live pulses
                // are a bonus on top of it: once a watcher closes the map (or for contacts
                // who never get the live pulses), their overdue pin and missed-update alert
                // must wait for the next *cadence* pulse, not fire two minutes after the
                // last 5s pulse. Watchers detect live streaming from the arrival gaps.
                val cadenceIntervalSec = (if (isSos) intervalManager.getIntervalMillis(settings)
                    else intervalManager.cadenceIntervalMillis(settings)) / 1000
                // Every cadence attempt is stored, including the rejected ones, so the
                // timeline has no hole and a gap can be explained from the stored reason.
                // Live-only pulses still do not add history rows, exactly as before.
                if (cadencePulse) heartbeatDao.insert(
                    HeartbeatEntity(
                        deviceId = pubHex,
                        displayName = settings.displayName,
                        timestamp = nowMs,
                        lat = fixLat,
                        lng = fixLng,
                        accuracy = fixAccuracy,
                        battery = battery,
                        motionState = motionStateLabel,
                        isSos = isSos,
                        receivedAt = nowMs,
                        pinColor = settings.pinColor,
                        speed = fixSpeed,
                        bearing = fixBearing,
                        altitude = fixAltitude,
                        expectedIntervalSeconds = cadenceIntervalSec,
                        capturedAt = fixCapturedAt,
                        capturedAtOffsetMinutes = captureOffsetMinutes,
                        source = fixProvider,
                        fixAgeSeconds = fixAgeSeconds,
                        status = verdict.status.dbValue,
                        rejectReason = verdict.rejectReason?.code
                    )
                )

                // Egress gate: a rejected reading stays in history and logs, but must never
                // enter a contacts/live-sharing payload.
                if (!verdict.accepted) return@launch
                // No position to share (an SOS attempt can reach here with no fix at all);
                // broadcasting 0,0 would be worse than silence.
                if (!hasFix) return@launch
                // GPS just resumed after a schedule suspension: the cached position predates
                // the window and must not be shipped stamped as current. The reading above is
                // still kept, and the location callback pulses as soon as a live fix lands.
                // SOS bypasses the hold - stale beats silent in an emergency.
                if (!isSos && awaitingFreshFix) return@launch

                // Skip remote broadcast if there's no network connection to avoid
                // wasting battery on failed radio activity and crypto. SOS is exempt: the
                // relay client queues undeliverable events and flushes them on reconnect,
                // so an alert raised in a dead zone still goes out once coverage returns
                // (receivers ignore SOS fixes older than 10 minutes).
                if (!isSos && !relayClient.isOnline) {
                    Log.d(TAG, "Heartbeat broadcast skipped: no network connection")
                    return@launch
                }

                val (dayIndex, currentMinute) = SharingSchedule.nowDayMinute()

                // Outside the overall schedule only contacts with a running temporary share get
                // this heartbeat (a temporary share overrides the schedule; see tempShareEndsAtSec).
                if (!isSos && !settings.heartbeatEnabled) {
                    Log.d(TAG, "Heartbeat suppressed: location sharing is off")
                    return@launch
                }
                val globalOpen = isSos || SharingSchedule.isActive(settings.globalScheduleRules, dayIndex, currentMinute)
                // The supervisor is exempt from the overall schedule (checked per recipient below).
                val supervised = supervisionOverridesSchedule(settings)
                if (!globalOpen && !tempShareRunning() && !supervised) {
                    Log.d(TAG, "Heartbeat suppressed: outside global schedule")
                    return@launch
                }

                // Move peer fetching and target filtering to IO dispatcher to keep the
                // main thread free for UI and location processing.
                val (targetRecipients, configMap) = withContext(Dispatchers.IO) {
                    val allPeers = peerDao.getAllPeers().first()
                    val configs = sharingConfigDao.getAll().associateBy { it.peerDeviceId }
                    val filtered = allPeers.filter { peer ->
                        val cfg = configs[peer.deviceId]
                        if (isSos) {
                            cfg?.isSosContact == true
                        } else {
                            val roleAllows = peer.locationRole == PeerEntity.ROLE_SEND ||
                                            peer.locationRole == PeerEntity.ROLE_SEND_RECEIVE
                            // A pause can't cut off the supervisor while supervised.
                            val toSupervisor = isActiveSupervisor(
                                settings.supervisionActive, settings.supervisorPubkey, peer.publicKeyHex
                            )
                            roleAllows && (toSupervisor || (cfg?.sharingEnabled ?: true))
                        }
                    }
                    // Between cadence pulses, only contacts actually watching get the
                    // live update; everyone else waits for the next cadence pulse.
                    val audience = if (cadencePulse) filtered else filtered.filter { peer ->
                        peer.publicKeyHex in liveViewers || peer.deviceId in liveViewers
                    }
                    audience to configs
                }

                if (targetRecipients.isEmpty()) {
                    Log.d(TAG, "No recipients for this heartbeat (isSos=$isSos, live=$livePulse)")
                    return@launch
                }

                var sentCount = 0

                // Encode and hash each contact's event on the Default dispatcher
                // to avoid skipping frames on the main thread.
                val nowSec = nowMs / 1000L
                withContext(Dispatchers.Default) {
                    targetRecipients.forEach { recipient ->
                        val cfg = configMap[recipient.deviceId]
                        val recipientTempShare = cfg?.temporaryShareEndsAtEpochSeconds?.let { it > nowSec } == true
                        val toSupervisor = isActiveSupervisor(
                            settings.supervisionActive, settings.supervisorPubkey, recipient.publicKeyHex
                        )
                        if (!globalOpen && !recipientTempShare && !toSupervisor) return@forEach

                        val peerRules = if (isSos || toSupervisor) emptyList() else cfg?.scheduleRules().orEmpty()
                        if (!isSos && cfg != null && !toSupervisor &&
                            !SharingSchedule.isPeerSharingActive(
                                peerRules, dayIndex, currentMinute,
                                cfg.temporaryShareEndsAtEpochSeconds, nowSec
                            )
                        ) return@forEach

                        // Suburb precision deliberately shares only an approximate area. Coarsen the
                        // position AND drop the fine-grained fields that would otherwise undo it:
                        // exact altitude is a strong location discriminator, and exact speed/bearing
                        // let a recipient dead-reckon a finer track than the ~1 km grid implies.
                        // The supervisor always gets the exact position while supervised.
                        val suburb = cfg.effectivePrecision() == PrecisionMode.SUBURB && !isSos && !toSupervisor
                        // Tell the recipient if updates stop on purpose before the next one is due
                        // (their missed-update alert fires after twice the interval), so a schedule
                        // window closing isn't mistaken for this device going dark.
                        val quietUntil = if (isSos) 0L else SharingSchedule.quietUntilMs(
                            // The supervisor is exempt from both schedules, so nothing should
                            // announce a planned pause to them.
                            globalRules = if (toSupervisor) emptyList() else settings.globalScheduleRules,
                            peerRules = peerRules,
                            tempEndsAtEpochSeconds = cfg?.temporaryShareEndsAtEpochSeconds,
                            nowMs = nowMs,
                            horizonMs = 2 * (cadenceIntervalSec * 1000L).coerceAtLeast(60_000L) + 60_000L,
                            zone = java.time.ZoneId.systemDefault(),
                        )
                        val (sendLat, sendLng) = if (suburb) {
                            SharingSchedule.toSuburbPrecision(fixLat, fixLng)
                        } else {
                            fixLat to fixLng
                        }

                        val payload = HeartbeatPayload(
                            deviceId = pubHex,
                            displayName = settings.displayName,
                            timestamp = Instant.now().toString(),
                            lat = sendLat,
                            lng = sendLng,
                            accuracy = if (suburb) 1100f else fixAccuracy,
                            battery = battery,
                            motionState = motionStateLabel,
                            isSos = isSos,
                            pinColor = settings.pinColor,
                            speed = if (suburb) 0f else fixSpeed,
                            bearing = if (suburb) 0f else fixBearing,
                            altitude = if (suburb) 0.0 else fixAltitude,
                            expectedIntervalSeconds = cadenceIntervalSec,
                            live = !cadencePulse,
                            quietUntilMs = quietUntil
                        )
                        // One recipient's failure (a malformed key, an encryption error) must not
                        // stop the heartbeat reaching everyone after it in the list.
                        try {
                            val payloadJson = Json.encodeToString(payload)

                            val kind = if (isSos) NostrEventKind.SOS_ALERT else NostrEventKind.HEARTBEAT
                            val event = NostrEvent.rumor(
                                pubKeyHex = pubHex,
                                kind = kind,
                                content = payloadJson,
                                tags = buildList {
                                    add(listOf("p", recipient.publicKeyHex))
                                    add(listOf("t", "locapeer-heartbeat"))
                                    // Let relays that honour NIP-40 drop it once it is no use:
                                    // a live-only pulse after minutes (no dense live trail kept
                                    // or replayed in catch-ups), a cadence pulse once it is past
                                    // the 7-day catch-up window.
                                    add(listOf("expiration", heartbeatExpirationSec(nowSec, cadencePulse).toString()))
                                },
                                crypto = crypto
                            )
                            // A live-only pulse is replaced seconds later, so it is sent now or
                            // dropped. Queued for an offline relay, a watched drive would push
                            // the regular heartbeats out of that relay's capped queue.
                            relayClient.publishEvent(event, queueIfUndelivered = cadencePulse)
                            sentCount++
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to send heartbeat to ${recipient.publicKeyHex.take(8)}", e)
                        }
                    }
                }
                Log.d(TAG, "Heartbeat sent to $sentCount/${targetRecipients.size} recipients (isSos=$isSos)")
            } catch (e: Exception) {
                // A cancelled scope must not look like a send failure.
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e(TAG, "Failed to send heartbeat", e)
            }
        }
        // An attempt without any position does not count as a pulse: the location callback
        // pulses as soon as the first fix lands only while lastPulseElapsedMs is still 0, and
        // counting an empty startup attempt would hold that first position back a whole
        // interval. Cadence spacing is unaffected; it follows lastAttemptElapsedMs.
        return hasFix
    }

    @SuppressLint("MissingPermission")
    private suspend fun seedLocationFromLastKnown() {
        if (lastLat != 0.0 || lastLng != 0.0) return
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                fusedLocation.lastLocation.addOnCompleteListener { task ->
                    try {
                        if (!cont.isActive || !isStarted || !sharingWindowOpen() ||
                            gpsSuspendedBySchedule || awaitingFreshFix || lastFixElapsedNanos > 0L
                        ) return@addOnCompleteListener
                        // task.result throws on a failed Task; a crash here would also
                        // leave the continuation suspended and the pulse never scheduled.
                        val loc = if (task.isSuccessful) task.result else null
                        // An old cached position would be broadcast stamped with the
                        // current time; better to wait for the first real fix instead.
                        // Age from the monotonic clock: a wall-clock change can't make a stale
                        // cached fix look fresh, or a fresh one look stale.
                        val ageMs = loc?.let {
                            if (it.elapsedRealtimeNanos > 0L) (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L
                            else System.currentTimeMillis() - it.time
                        }
                        if (loc != null && ageMs != null && ageMs in 0..MAX_SEED_AGE_MS) {
                            lastLat = loc.latitude
                            lastLng = loc.longitude
                            lastAccuracy = loc.accuracy
                            lastFixCapturedAtMs = loc.time
                            lastFixProvider = loc.provider ?: ""
                            lastFixElapsedNanos = loc.elapsedRealtimeNanos
                            // Seed the outlier filter too, so the first live fix
                            // is sanity-checked against this cached position.
                            locationFilter.accept(loc.latitude, loc.longitude, loc.accuracy, loc.elapsedRealtimeNanos)
                            Log.d(TAG, "Pre-seeded location from lastLocation cache")
                            // If we just seeded the first location, trigger a pulse immediately 
                            // so the user sees their pin on the map without waiting for the first scheduled tick.
                            if (isStarted && lastPulseElapsedMs == 0L) {
                                pulseNow()
                            }
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Could not pre-seed location: ${e.message}")
                    } finally {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Could not pre-seed location: ${e.message}")
        }
    }

    private fun getBatteryLevel(): Int {
        // Safe cast: a missing service must not turn a pulse into a ClassCastException.
        val level = (getSystemService(BATTERY_SERVICE) as? BatteryManager)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        return if (level < 0) 100 else level
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            setPackage(packageName)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (isSos) getString(R.string.notif_sos_active_title) else getString(R.string.notification_heartbeat_title)
        val text = if (isSos) getString(R.string.notif_sos_active_text) else getString(R.string.notification_heartbeat_text)
        val icon = if (isSos) R.drawable.ic_notif_alert else R.drawable.ic_notif_location
        val color = if (isSos) 0xFFD32F2F.toInt() else 0xFF1976D2.toInt()

        return NotificationCompat.Builder(this, CHANNEL_ID_HEARTBEAT)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setColor(color)
            .setColorized(isSos)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(if (isSos) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_LOW)
            .setCategory(if (isSos) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_SERVICE)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .build()
    }

    private fun updateServiceNotification() {
        notificationManager.notify(NOTIFICATION_ID_HEARTBEAT, buildNotification())
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID_HEARTBEAT,
            getString(R.string.channel_name_heartbeat),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_desc_heartbeat)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        sosManager.onServiceDestroyed()
        isRunning = false
        isStarted = false
        if (::arrivalAnnouncer.isInitialized) arrivalAnnouncer.reset()
        stopLocationWatchdog()
        handler.removeCallbacks(heartbeatRunnable)
        handler.removeCallbacks(locationBoostDowngrade)
        handler.removeCallbacks(stationaryAnchorDowngrade)
        handler.removeCallbacks(stationaryPollRelax)
        try {
            unregisterReceiver(batteryEventReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister battery receiver", e)
        }
        stopActivityRecognition()
        try {
            (getSystemService(ALARM_SERVICE) as AlarmManager).cancel(pulseCheckIntent())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel doze backstop alarm", e)
        }
        try {
            if (::fusedLocation.isInitialized) {
                fusedLocation.removeLocationUpdates(locationCallback)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Failed to remove updates: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error during onDestroy", e)
        }
        super.onDestroy()
    }
}

internal fun activityTransitionFlags(sdk: Int): Int =
    PendingIntent.FLAG_UPDATE_CURRENT or
        (if (sdk >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)

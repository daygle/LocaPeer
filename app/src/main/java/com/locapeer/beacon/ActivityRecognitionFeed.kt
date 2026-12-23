package com.locapeer.beacon

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

private const val TAG = "ActivityRecognitionFeed"

/**
 * The phone's motion sensors as [HeartbeatService] uses them: the Activity Recognition subscription
 * and its latest reading. What a new reading changes is up to the service.
 */
internal class ActivityRecognitionFeed(private val context: Context) {
    /** True once the Activity Recognition transition subscription is active. */
    var isRegistered = false
        private set
    private var generation = 0L

    /**
     * The latest reading, or null until the first transition fires (also when Activity Recognition
     * is unavailable or its permission was denied). Fused with the GPS classifier's state to produce
     * the stored/broadcast label - see [MotionFusion.fuse].
     */
    @Volatile var state: MotionState? = null
        private set
    /** Elapsed-time stamp of the last transition (any type, including a repeat of the
     *  current state), so [isStale] can strip a silently-dead feed of its authority. */
    @Volatile private var stateAtMs = 0L

    /**
     * True when the AR reading is old enough that a missed transition is plausible
     * (e.g. the STILL after parking never arrived). See [MotionFusion.AR_STALE_MS]
     * for how staleness changes the fusion rules.
     */
    fun isStale(): Boolean =
        state != null &&
            SystemClock.elapsedRealtime() - stateAtMs > MotionFusion.AR_STALE_MS

    /**
     * True when the motion sensors positively agree the device is at rest. AR reports on
     * transitions only, so its latest STILL stays valid however old it is: leaving would
     * have produced a new transition. Requiring an actual reading (not just the permission)
     * proves the AR feed is alive on this device before GPS is allowed to lean on it.
     */
    fun confirmsStill(): Boolean = state == MotionState.STATIONARY

    /** True while Activity Recognition is registered and has delivered a reading, proving
     *  its feed works on this device, so it can be trusted to report a change of motion. */
    fun isLive(): Boolean = isRegistered && state != null

    /** True while Activity Recognition's latest reading is "in a vehicle", so it will report
     *  the end of the drive itself. A STILL at a red light or on parking ends it. */
    fun confirmsDriving(): Boolean = isLive() && state == MotionState.DRIVING

    fun isUsable(): Boolean = isRegistered && hasPermission()

    /** A reading and the one before it. */
    data class Reading(val previous: MotionState?, val current: MotionState)

    /** Takes over the newest ENTER transition; ignores types with no usable motion signal, so a
     *  stale-but-valid reading is never clobbered. */
    fun read(intent: Intent?): Reading? {
        if (intent == null || !ActivityTransitionResult.hasResult(intent)) return null
        val event = ActivityTransitionResult.extractResult(intent)?.transitionEvents
            ?.lastOrNull { it.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER } ?: return null
        val mapped = MotionFusion.fromActivityType(event.activityType) ?: return null
        val reading = Reading(state, mapped)
        state = mapped
        // Every event refreshes the staleness clock, including a re-entry of
        // the current state: a repeated reading is fresh evidence.
        stateAtMs = SystemClock.elapsedRealtime()
        Log.d(TAG, "Activity Recognition -> $mapped")
        return reading
    }

    /** The device has provably left, so a "still" reading is wrong. */
    fun dropStill() {
        if (state == MotionState.STATIONARY) state = null
    }

    /** Drops the reading and any subscription still being made. [unsubscribe] ends the subscription. */
    fun forget() {
        generation++
        isRegistered = false
        state = null
        stateAtMs = 0L
    }

    @SuppressLint("MissingPermission")
    fun unsubscribe() {
        // Always attempt removal, even if the permission is now missing: if the user
        // revoked ACTIVITY_RECOGNITION while updates were registered, guarding on the
        // permission here would leave the transition PendingIntent live and keep waking
        // the service. Removal needs no permission; SecurityException is caught below.
        try {
            ActivityRecognition.getClient(context)
                .removeActivityTransitionUpdates(activityTransitionIntent())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove activity transition updates", e)
        }
    }

    /** True when Activity Recognition can be used: the runtime permission exists on
     *  Android 10+, and is a normal install-time permission (auto-granted) below that. */
    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    private fun transitionTarget() = Intent(context, HeartbeatService::class.java).apply {
        setPackage(context.packageName)
        action = ACTION_ACTIVITY_TRANSITION
    }

    // Play services fills in the transition extras. Only this explicit, non-exported
    // service is the target. Before Android 12 PendingIntents are mutable by default.
    private fun activityTransitionIntent(): PendingIntent = PendingIntent.getForegroundService(
        context, 1, transitionTarget(), activityTransitionFlags(Build.VERSION.SDK_INT)
    )

    @SuppressLint("MissingPermission")
    private fun retireLegacyTransitionIntent() {
        // Mutability is part of token identity. Look up the old token without creating one.
        val old = PendingIntent.getForegroundService(
            context, 1, transitionTarget(), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        try {
            ActivityRecognition.getClient(context).removeActivityTransitionUpdates(old)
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
    fun subscribe() {
        retireLegacyTransitionIntent()
        if (!hasPermission()) {
            Log.d(TAG, "Activity Recognition unavailable; motion labels use GPS only")
            return
        }
        // Already subscribed: a permission refresh must not queue the same request again.
        if (isRegistered) return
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
        val generation = ++this.generation
        isRegistered = true
        try {
            ActivityRecognition.getClient(context)
                .requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), activityTransitionIntent())
                .addOnFailureListener {
                    if (generation == this.generation) isRegistered = false
                    Log.w(TAG, "Failed to subscribe to activity transitions", it)
                }
        } catch (e: Exception) {
            isRegistered = false
            Log.w(TAG, "Activity Recognition subscription error", e)
        }
    }
}

internal fun activityTransitionFlags(sdk: Int): Int =
    PendingIntent.FLAG_UPDATE_CURRENT or
        (if (sdk >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)

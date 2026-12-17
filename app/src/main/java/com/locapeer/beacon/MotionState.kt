package com.locapeer.beacon

enum class MotionState {
    STATIONARY,
    WALKING,
    RUNNING,
    DRIVING,
    CYCLING,
    UNKNOWN,
}

/** True when the state means the device is travelling, rather than resting or not yet
 *  classified. Shared by the cadence/classification logic and [ArrivalPulse]. */
internal fun MotionState.isMoving(): Boolean =
    this == MotionState.WALKING || this == MotionState.RUNNING ||
        this == MotionState.CYCLING || this == MotionState.DRIVING

package com.locapeer.util

import com.locapeer.R
import com.locapeer.beacon.MotionState

/** Maps wire and stored motion names to localized labels. Unknown values use the generic label. */
internal fun motionLabelResource(motionState: String): Int =
    when (MotionState.entries.firstOrNull { it.name.equals(motionState, ignoreCase = true) }) {
        MotionState.STATIONARY -> R.string.motion_stationary
        MotionState.WALKING -> R.string.motion_walking
        MotionState.RUNNING -> R.string.motion_running
        MotionState.CYCLING -> R.string.motion_cycling
        // Android only reports "in a vehicle": a car, bus, train or ferry.
        MotionState.DRIVING -> R.string.motion_driving
        MotionState.UNKNOWN, null -> R.string.fallback_unknown
    }

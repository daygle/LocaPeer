package com.locapeer.beacon

/**
 * The motion state from GPS speeds. Consecutive samples have to agree before it switches (see
 * [MotionMath.samplesRequiredToSwitch]), so a single noisy speed doesn't churn the location request
 * and the pulse schedule.
 */
internal class MotionClassifier {
    @Volatile var state = MotionState.UNKNOWN
        private set
    private var candidate = MotionState.UNKNOWN
    private var candidateCount = 0

    /** Returns the state before this sample when the sample switched it, or null. */
    fun sample(newState: MotionState): MotionState? {
        if (newState == state) {
            candidateCount = 0
            return null
        }
        if (newState == candidate) {
            candidateCount++
        } else {
            candidate = newState
            candidateCount = 1
        }
        val previous = state
        if (candidateCount < MotionMath.samplesRequiredToSwitch(previous, newState) && previous != MotionState.UNKNOWN) return null
        state = newState
        candidateCount = 0
        return previous
    }

    /** The device has provably left the place it was still at: the next sample decides. */
    fun reset() {
        state = MotionState.UNKNOWN
        candidateCount = 0
    }
}

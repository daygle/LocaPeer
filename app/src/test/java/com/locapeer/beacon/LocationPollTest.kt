package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Test

class LocationPollTest {
    @Test
    fun `low battery polls about three times per heartbeat`() {
        assertEquals(10 * 60_000L, lowBatteryPollMs(30 * 60_000L))
        assertEquals(5 * 60_000L, lowBatteryPollMs(15 * 60_000L))
    }

    @Test
    fun `low battery poll stays within its bounds`() {
        // Slowest selectable interval: capped so a departure is still seen within 10 minutes.
        assertEquals(10 * 60_000L, lowBatteryPollMs(120 * 60_000L))
        // Never faster than the previous fixed 2-minute poll.
        assertEquals(2 * 60_000L, lowBatteryPollMs(60_000L))
    }

    @Test
    fun `on foot and cycling relax only while activity recognition is live`() {
        for (state in listOf(MotionState.WALKING, MotionState.RUNNING, MotionState.CYCLING)) {
            assertEquals(60_000L, movingPollMs(state, arFeedLive = true))
            assertEquals(30_000L, movingPollMs(state, arFeedLive = false))
        }
    }

    @Test
    fun `driving and unknown keep the fast poll`() {
        for (state in listOf(MotionState.DRIVING, MotionState.UNKNOWN)) {
            assertEquals(30_000L, movingPollMs(state, arFeedLive = true))
            assertEquals(30_000L, movingPollMs(state, arFeedLive = false))
        }
    }
}

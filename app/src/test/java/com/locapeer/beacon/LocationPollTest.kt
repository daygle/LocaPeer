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
    fun `unknown keeps the fast poll`() {
        assertEquals(30_000L, movingPollMs(MotionState.UNKNOWN, arFeedLive = true))
        assertEquals(30_000L, movingPollMs(MotionState.UNKNOWN, arFeedLive = false))
    }

    @Test
    fun `driving poll follows a longer driving interval up to a minute`() {
        // Up to 2 minutes, which covers the default of 1: the fast poll.
        assertEquals(30_000L, drivingPollMs(1 * 60_000L, arConfirmsDriving = true))
        assertEquals(30_000L, drivingPollMs(2 * 60_000L, arConfirmsDriving = true))
        assertEquals(45_000L, drivingPollMs(3 * 60_000L, arConfirmsDriving = true))
        assertEquals(60_000L, drivingPollMs(4 * 60_000L, arConfirmsDriving = true))
        assertEquals(60_000L, drivingPollMs(10 * 60_000L, arConfirmsDriving = true))
    }

    @Test
    fun `driving keeps the fast poll when only GPS can notice the arrival`() {
        for (minutes in 1L..10L) {
            assertEquals(30_000L, drivingPollMs(minutes * 60_000L, arConfirmsDriving = false))
        }
    }

    @Test fun `locations another app asked for are taken only while they may be`() {
        assertEquals(5_000L, minUpdateIntervalMs(30_000L, useSharedFixes = true))
        assertEquals(15_000L, minUpdateIntervalMs(30_000L, useSharedFixes = false))
        // Live view is quicker already.
        assertEquals(2_500L, minUpdateIntervalMs(5_000L, useSharedFixes = true))
    }
}

package com.locapeer.data.entity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatOrderTest {
    private val minute = 60_000L

    /** Sent [sentAt] by the contact's clock and received [receivedAt] by ours, in minutes. */
    private fun beat(sentAt: Long, receivedAt: Long) = HeartbeatEntity(
        deviceId = "p", displayName = "Alex", timestamp = sentAt * minute, receivedAt = receivedAt * minute,
        lat = 0.0, lng = 0.0, accuracy = 5f, battery = 50, motionState = "STILL", expectedIntervalSeconds = 60
    )

    private fun assertOrder(first: HeartbeatEntity, second: HeartbeatEntity) {
        assertTrue(first.isSentBefore(second))
        assertFalse(second.isSentBefore(first))
    }

    @Test fun `the contact's clock decides, whatever arrives first`() = assertOrder(beat(100, 105), beat(101, 101))

    @Test fun `a clock that is always ahead still decides`() = assertOrder(beat(140, 105), beat(141, 101))

    @Test fun `a position from before the clock was set right is the older one`() = assertOrder(beat(140, 100), beat(101, 101))
}

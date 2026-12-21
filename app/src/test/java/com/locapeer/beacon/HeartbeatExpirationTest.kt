package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatExpirationTest {

    private val now = 1_800_000_000L

    @Test
    fun `cadence heartbeat expires after seven days`() {
        assertEquals(now + 7L * 24 * 3600, heartbeatExpirationSec(now, cadencePulse = true))
    }

    @Test
    fun `live-only pulse keeps its short expiry`() {
        assertEquals(now + LIVE_EVENT_RELAY_TTL_S, heartbeatExpirationSec(now, cadencePulse = false))
    }

    @Test
    fun `relay ttl covers the whole catch-up window`() {
        // The receiver's heartbeat catch-up reaches back exactly this far; an expiry shorter
        // than that would let relays drop beats a contact coming back online still needs.
        assertEquals(7L * 24 * 3600, HEARTBEAT_RELAY_TTL_S)
    }
}

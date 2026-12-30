package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveTest {
    private fun action(connected: Boolean, probeUnanswered: Boolean, received: Long = 0, stillSending: Boolean = false) =
        keepAliveAction(connected, probeUnanswered, received, stillSending)

    @Test
    fun `a relay without an open socket is left alone`() {
        assertEquals(KeepAliveAction.NONE, action(connected = false, probeUnanswered = false))
        assertEquals(KeepAliveAction.NONE, action(connected = false, probeUnanswered = true))
    }

    @Test
    fun `a relay that answered since the last probe is probed again`() {
        assertEquals(KeepAliveAction.PROBE, action(connected = true, probeUnanswered = false))
    }

    @Test
    fun `a probe still unanswered a whole interval later recycles the socket`() {
        assertEquals(KeepAliveAction.RECYCLE, action(connected = true, probeUnanswered = true))
    }

    @Test
    fun `a relay still sending a large message is waited for`() {
        assertEquals(KeepAliveAction.WAIT, action(connected = true, probeUnanswered = true, received = LARGE_MESSAGE_BYTES))
        // A few WebSocket pings are not a message on its way.
        assertEquals(
            KeepAliveAction.RECYCLE, action(connected = true, probeUnanswered = true, received = LARGE_MESSAGE_BYTES - 1)
        )
    }

    @Test
    fun `a relay that may not have the probe yet is waited for`() {
        assertEquals(KeepAliveAction.WAIT, action(connected = true, probeUnanswered = true, stillSending = true))
    }

    @Test
    fun `a check is due once its interval has passed, asleep or not`() {
        assertEquals(20_000L, keepAliveDelayMs(120_000L, sinceTickElapsedMs = 100_000L, sinceTickUptimeMs = 100_000L))
        assertEquals(0L, keepAliveDelayMs(120_000L, sinceTickElapsedMs = 120_000L, sinceTickUptimeMs = 120_000L))
        // Asleep for most of an hour.
        assertEquals(0L, keepAliveDelayMs(300_000L, sinceTickElapsedMs = 3_000_000L, sinceTickUptimeMs = 40_000L))
    }

    @Test
    fun `a phone that has only just woken up may still have the answer to read`() {
        assertEquals(4_000L, keepAliveDelayMs(300_000L, sinceTickElapsedMs = 3_000_000L, sinceTickUptimeMs = 1_000L))
    }
}

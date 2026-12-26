package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveTest {
    @Test
    fun `a relay without an open socket is left alone`() {
        assertEquals(KeepAliveAction.NONE, keepAliveAction(connected = false, probeUnanswered = false, receivedSinceLastTick = 0))
        assertEquals(KeepAliveAction.NONE, keepAliveAction(connected = false, probeUnanswered = true, receivedSinceLastTick = 0))
    }

    @Test
    fun `a relay that answered since the last probe is probed again`() {
        assertEquals(KeepAliveAction.PROBE, keepAliveAction(connected = true, probeUnanswered = false, receivedSinceLastTick = 0))
    }

    @Test
    fun `a probe still unanswered a whole interval later recycles the socket`() {
        assertEquals(KeepAliveAction.RECYCLE, keepAliveAction(connected = true, probeUnanswered = true, receivedSinceLastTick = 0))
    }

    @Test
    fun `a relay still sending a large message is waited for`() {
        fun action(received: Long) =
            keepAliveAction(connected = true, probeUnanswered = true, receivedSinceLastTick = received)
        assertEquals(KeepAliveAction.WAIT, action(KEEPALIVE_PROGRESS_BYTES))
        // A few WebSocket pings are not a message on its way.
        assertEquals(KeepAliveAction.RECYCLE, action(KEEPALIVE_PROGRESS_BYTES - 1))
    }
}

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
}

package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveTest {
    @Test
    fun `a relay without an open socket is left alone`() {
        assertEquals(KeepAliveAction.NONE, keepAliveAction(connected = false, probeUnanswered = false))
        assertEquals(KeepAliveAction.NONE, keepAliveAction(connected = false, probeUnanswered = true))
    }

    @Test
    fun `a relay that answered since the last probe is probed again`() {
        assertEquals(KeepAliveAction.PROBE, keepAliveAction(connected = true, probeUnanswered = false))
    }

    @Test
    fun `a probe still unanswered a whole interval later recycles the socket`() {
        assertEquals(KeepAliveAction.RECYCLE, keepAliveAction(connected = true, probeUnanswered = true))
    }
}

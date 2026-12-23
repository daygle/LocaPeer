package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveViewResumeWaitTest {
    private val now = 1_000_000L
    private val pause = LIVE_VIEW_SESSION_GAP_MS + 5_000L

    @Test fun `reselecting a contact whose session was capped waits out the pause`() {
        assertEquals(pause - 10_000L, liveViewResumeWaitMs(setOf("a"), mapOf("a" to now - 10_000L), now))
    }

    @Test fun `another contact goes live at once`() {
        assertEquals(0L, liveViewResumeWaitMs(setOf("b"), mapOf("a" to now), now))
    }

    @Test fun `a pause that is already over adds no wait`() {
        assertEquals(0L, liveViewResumeWaitMs(setOf("a"), mapOf("a" to now - pause - 1L), now))
    }
}

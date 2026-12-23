package com.locapeer.beacon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRequestFreshnessTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    @Test fun `a request sent just now is fresh at once`() {
        val freshness = LiveRequestFreshness()
        assertTrue(freshness.isFresh("a", now, now, 0))
        assertTrue(freshness.isFresh("b", now - 59_000, now, 0))
    }

    @Test fun `a contact whose clock is wrong goes live with their second request`() {
        for (skew in listOf(-hour, hour)) {
            val freshness = LiveRequestFreshness()
            assertFalse(freshness.isFresh("a", now + skew, now, 0))
            for (i in 1..5) {
                val t = i * LIVE_VIEW_RESEND_MS + 500
                assertTrue(freshness.isFresh("a", now + skew + i * LIVE_VIEW_RESEND_MS, now + t, t))
            }
        }
    }

    @Test fun `old requests delivered together are not fresh`() {
        val freshness = LiveRequestFreshness()
        for (i in 0..5) {
            assertFalse(freshness.isFresh("a", now - hour + i * LIVE_VIEW_RESEND_MS, now, i * 100L))
        }
        // Nor newest first, nor the same one again.
        assertFalse(freshness.isFresh("a", now - hour, now, 20_000))
        assertFalse(freshness.isFresh("a", now - hour + 5 * LIVE_VIEW_RESEND_MS, now, 20_500))
    }

    @Test fun `one old request after a pause is not fresh, and contacts are kept apart`() {
        val freshness = LiveRequestFreshness()
        assertFalse(freshness.isFresh("a", now - hour, now, 0))
        assertFalse(freshness.isFresh("b", now - hour + LIVE_VIEW_RESEND_MS, now, LIVE_VIEW_RESEND_MS))
        assertFalse(freshness.isFresh("a", now - hour + 600_000, now, 600_000))
    }
}

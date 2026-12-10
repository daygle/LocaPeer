package com.locapeer.subscriber

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreshnessWindowTest {
    private val now = 1_800_000_000L

    @Test fun `events inside the window are fresh`() {
        assertFalse(outsideFreshnessWindow(now, 300, now))
        assertFalse(outsideFreshnessWindow(now - 299, 300, now))
        assertFalse(outsideFreshnessWindow(now + 300, 300, now))
    }

    @Test fun `old events are rejected`() {
        assertTrue(outsideFreshnessWindow(now - 301, 300, now))
    }

    @Test fun `far-future events are rejected so they can't stay fresh for replay`() {
        assertTrue(outsideFreshnessWindow(now + 301, 300, now))
        assertTrue(outsideFreshnessWindow(now + 86_400L * 365, 86_400, now))
    }
}

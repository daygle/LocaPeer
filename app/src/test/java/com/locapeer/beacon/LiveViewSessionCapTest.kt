package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveViewSessionCapTest {
    private val registry = LiveViewRegistry()
    private val cap = LIVE_VIEW_MAX_SESSION_MS + LIVE_VIEW_SESSION_CAP_SLACK_MS

    /** A viewer re-sending every [LIVE_VIEW_RESEND_MS] from [from] until [until]. */
    private fun requestEvery20s(viewer: String, from: Long, until: Long): Long {
        var t = from
        while (t < until) {
            registry.grant(viewer, now = t)
            t += LIVE_VIEW_RESEND_MS
        }
        return t
    }

    @Test
    fun `requests are granted until the session cap`() {
        val t = requestEvery20s("v", from = 1_000L, until = 1_000L + cap)
        assertTrue("v" in registry.activeViewers(now = t - LIVE_VIEW_RESEND_MS))
        registry.grant("v", now = t)
        // Refused: the lease is not extended and lapses on its own.
        assertFalse("v" in registry.activeViewers(now = t + LIVE_VIEW_LEASE_MS))
    }

    @Test
    fun `a capped viewer that keeps asking stays refused`() {
        var t = requestEvery20s("v", from = 1_000L, until = 1_000L + cap + 60_000L)
        t = requestEvery20s("v", from = t, until = t + 10 * 60_000L)
        assertFalse("v" in registry.activeViewers(now = t))
    }

    @Test
    fun `a pause after the cap starts a new session`() {
        val t = requestEvery20s("v", from = 1_000L, until = 1_000L + cap + 60_000L)
        val resume = t + LIVE_VIEW_SESSION_GAP_MS + 5_000L
        registry.grant("v", now = resume)
        assertTrue("v" in registry.activeViewers(now = resume))
    }

    @Test
    fun `a reselect within the session gap continues the same session`() {
        val t = requestEvery20s("v", from = 1_000L, until = 1_000L + 10 * 60_000L)
        // Short pause, then asking again: still the session that began at 1_000.
        val end = requestEvery20s("v", from = t + 5_000L, until = 1_000L + cap + 60_000L)
        assertFalse("v" in registry.activeViewers(now = end))
    }

    @Test
    fun `the viewer side cap stops before the watched side refuses`() {
        // A viewer on the current app stops asking at LIVE_VIEW_MAX_SESSION_MS; every one
        // of its requests, even delivered late, falls inside the watched side's cap.
        var t = 1_000L
        while (t - 1_000L < LIVE_VIEW_MAX_SESSION_MS) {
            registry.grant("v", now = t)
            assertTrue("v" in registry.activeViewers(now = t))
            t += LIVE_VIEW_RESEND_MS
        }
    }

    @Test
    fun `viewers are capped independently`() {
        requestEvery20s("a", from = 1_000L, until = 1_000L + cap + 60_000L)
        val t = 1_000L + cap + 60_000L
        assertEquals(LiveViewRegistry.Grant.FIRST_VIEWER, registry.grant("b", now = t))
        assertEquals(setOf("b"), registry.activeViewers(now = t + 1_000L))
    }

    @Test
    fun `revoking clears the session`() {
        requestEvery20s("v", from = 1_000L, until = 1_000L + cap + 60_000L)
        val t = 1_000L + cap + 60_000L
        registry.revoke("v")
        registry.grant("v", now = t)
        assertTrue("v" in registry.activeViewers(now = t))
    }

    @Test
    fun `a grant says what it changed`() {
        assertEquals(LiveViewRegistry.Grant.FIRST_VIEWER, registry.grant("a", now = 1_000L))
        assertEquals(LiveViewRegistry.Grant.RENEWED, registry.grant("a", now = 2_000L))
        assertEquals(LiveViewRegistry.Grant.NEW_VIEWER, registry.grant("b", now = 3_000L))
        // Refused, although the lease from the last granted request is still running.
        val t = requestEvery20s("c", from = 1_000L, until = 1_000L + cap)
        assertEquals(LiveViewRegistry.Grant.REFUSED, registry.grant("c", now = t))
        assertTrue("c" in registry.activeViewers(now = t))
    }
}

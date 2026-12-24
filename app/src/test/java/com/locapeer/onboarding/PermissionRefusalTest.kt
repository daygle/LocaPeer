package com.locapeer.onboarding

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionRefusalTest {
    private var rationale = false
    private var now = 1_000L
    private val refusal = PermissionRefusal({ rationale }, { now })

    /** Asks once; the answer comes after [tookMs] and leaves the rationale due or not. */
    private fun refuse(tookMs: Long, rationaleAfter: Boolean): Boolean {
        refusal.onAsk()
        now += tookMs
        rationale = rationaleAfter
        return refusal.onRefused()
    }

    @Test fun `Android's own answer leads to the settings at once`() {
        assertTrue(refuse(tookMs = 150, rationaleAfter = false))
        assertTrue(refusal.isForGood)
    }

    @Test fun `closing the first dialog does not`() {
        assertFalse(refuse(tookMs = 2_000, rationaleAfter = false))
        assertFalse(refusal.isForGood)
    }

    @Test fun `refusing in the dialog does not either, but the second time only the settings are left`() {
        assertFalse(refuse(tookMs = 2_000, rationaleAfter = true))
        assertFalse(refusal.isForGood)
        assertFalse(refuse(tookMs = 2_000, rationaleAfter = false))
        assertTrue(refusal.isForGood)
        assertTrue(refuse(tookMs = 150, rationaleAfter = false))
    }

    @Test fun `a slow phone needs a second tap`() {
        assertFalse(refuse(tookMs = 900, rationaleAfter = false))
        assertTrue(refuse(tookMs = 900, rationaleAfter = false))
    }

    @Test fun `an answer to a request from before the screen was rebuilt is the user's`() {
        assertFalse(refusal.onRefused())
    }
}

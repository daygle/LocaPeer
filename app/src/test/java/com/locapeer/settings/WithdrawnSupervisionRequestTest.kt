package com.locapeer.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A late accept is declined only when it answers a registration this device withdrew. */
class WithdrawnSupervisionRequestTest {

    private val now = 1_700_000_000_000L
    private val pubkey = "aa".repeat(32)
    private val withdrawn = listOf(
        WithdrawnSupervisionRequest(supervisorPubkey = pubkey, requestedAt = 1_699_999_000L, withdrawnAtMs = now - 60_000L)
    )

    @Test
    fun `an accept for the withdrawn registration matches`() {
        assertTrue(withdrawn.matchesWithdrawnRequest(pubkey, 1_699_999_000L, now))
    }

    @Test
    fun `an accept for a different registration does not match`() {
        assertFalse(withdrawn.matchesWithdrawnRequest(pubkey, 1_699_999_001L, now))
    }

    @Test
    fun `an accept from another supervisor does not match`() {
        assertFalse(withdrawn.matchesWithdrawnRequest("bb".repeat(32), 1_699_999_000L, now))
    }

    @Test
    fun `an older build without a request time matches the withdrawn supervisor`() {
        assertTrue(withdrawn.matchesWithdrawnRequest(pubkey, null, now))
    }

    @Test
    fun `a withdrawn registration older than a day does not match`() {
        val old = listOf(withdrawn.first().copy(withdrawnAtMs = now - WITHDRAWN_REQUEST_MAX_AGE_MS - 1))
        assertFalse(old.matchesWithdrawnRequest(pubkey, 1_699_999_000L, now))
    }

    @Test
    fun `the pubkey comparison ignores case`() {
        assertTrue(withdrawn.matchesWithdrawnRequest(pubkey.uppercase(), 1_699_999_000L, now))
    }

    @Test
    fun `an empty record matches nothing`() {
        assertFalse(emptyList<WithdrawnSupervisionRequest>().matchesWithdrawnRequest(pubkey, null, now))
    }
}

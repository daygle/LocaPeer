package com.locapeer.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A late accept is declined only when it answers a registration this device withdrew. */
class WithdrawnSupervisionRequestTest {

    private val now = 1_700_000_000_000L
    private val pubkey = "aa".repeat(32)

    private fun request(requestedAt: Long, withdrawnAtMs: Long = now - 60_000L) =
        WithdrawnSupervisionRequest(pubkey, requestedAt, withdrawnAtMs)

    private val withdrawn = listOf(request(1_699_999_000L))

    @Test
    fun `an accept for the withdrawn registration matches`() {
        assertEquals(request(1_699_999_000L), withdrawn.matchingWithdrawnRequest(pubkey, 1_699_999_000L, now))
    }

    @Test
    fun `an accept for a different registration does not match`() {
        assertNull(withdrawn.matchingWithdrawnRequest(pubkey, 1_699_999_001L, now))
    }

    @Test
    fun `an accept from another supervisor does not match`() {
        assertNull(withdrawn.matchingWithdrawnRequest("bb".repeat(32), 1_699_999_000L, now))
    }

    @Test
    fun `a withdrawn registration older than a day does not match`() {
        val old = listOf(request(1_699_999_000L, now - WITHDRAWN_REQUEST_MAX_AGE_MS - 1))
        assertNull(old.matchingWithdrawnRequest(pubkey, 1_699_999_000L, now))
    }

    @Test
    fun `the pubkey comparison ignores case`() {
        assertEquals(
            request(1_699_999_000L),
            withdrawn.matchingWithdrawnRequest(pubkey.uppercase(), 1_699_999_000L, now)
        )
    }

    @Test
    fun `an empty record matches nothing`() {
        assertNull(
            emptyList<WithdrawnSupervisionRequest>().matchingWithdrawnRequest(pubkey, 1_699_999_000L, now)
        )
    }

    @Test
    fun `an accept without a request time cannot consume either withdrawal`() {
        val first = request(1_699_990_000L)
        val second = request(1_699_999_000L)
        val both = listOf(first, second)

        assertNull(both.matchingWithdrawnRequest(pubkey, null, now))
        assertNull(listOf(first).matchingWithdrawnRequest(pubkey, null, now))
    }

    @Test
    fun `replaying one accept cannot match a different withdrawal from the same supervisor`() {
        val first = request(1_699_990_000L)
        val second = request(1_699_999_000L)
        val both = listOf(first, second)

        assertEquals(second, both.matchingWithdrawnRequest(pubkey, second.requestedAt, now))
        val remaining = both - second
        assertNull(remaining.matchingWithdrawnRequest(pubkey, second.requestedAt, now))
        assertEquals(first, remaining.matchingWithdrawnRequest(pubkey, first.requestedAt, now))
    }

    @Test
    fun `removing a contact forgets only its own withdrawn registrations`() {
        val otherSupervisor = WithdrawnSupervisionRequest("bb".repeat(32), 1_699_999_000L, now - 60_000L)
        val kept = forgottenWithdrawnRequests(
            listOf(request(1_699_990_000L), request(1_699_999_000L), otherSupervisor),
            pubkey
        )
        assertEquals(listOf(otherSupervisor), kept)
    }
}

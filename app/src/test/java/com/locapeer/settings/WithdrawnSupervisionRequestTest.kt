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
    fun `an older build without a request time matches the withdrawn supervisor`() {
        assertEquals(
            request(1_699_999_000L),
            withdrawn.matchingWithdrawnRequest(pubkey, null, now)
        )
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
            emptyList<WithdrawnSupervisionRequest>().matchingWithdrawnRequest(pubkey, null, now)
        )
    }

    /**
     * Regression: two withdrawals with the same supervisor, both answered by a legacy accept that
     * carries no request time. The matcher must return a distinct registration each time, so the
     * second one is not skipped under the first one's deduplication key.
     */
    @Test
    fun `two legacy withdrawals with one supervisor are matched one at a time`() {
        val first = request(1_699_990_000L)
        val second = request(1_699_999_000L)
        val both = listOf(first, second)

        // The first accept (no timestamp) is charged to the newest withdrawal.
        assertEquals(second, both.matchingWithdrawnRequest(pubkey, null, now))
        // Once it is answered and removed, the next legacy accept matches the older one.
        val remaining = both - second
        assertEquals(first, remaining.matchingWithdrawnRequest(pubkey, null, now))
    }
}

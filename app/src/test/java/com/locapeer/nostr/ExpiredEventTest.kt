package com.locapeer.nostr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpiredEventTest {

    private fun event(vararg tags: List<String>) =
        NostrEvent(id = "", pubkey = "", createdAt = 0, kind = 1040, tags = tags.toList(), content = "")

    @Test
    fun `an event expires once its expiration is reached`() {
        val live = event(listOf("p", "ab"), listOf("expiration", "1300"))
        assertFalse(isExpired(live, 1299))
        assertTrue(isExpired(live, 1300))
    }

    @Test
    fun `an event with no usable expiration never expires`() {
        assertFalse(isExpired(event(listOf("p", "ab")), Long.MAX_VALUE))
        assertFalse(isExpired(event(listOf("expiration", "soon")), Long.MAX_VALUE))
        assertFalse(isExpired(event(listOf("expiration")), Long.MAX_VALUE))
    }
}

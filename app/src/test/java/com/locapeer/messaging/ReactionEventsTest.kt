package com.locapeer.messaging

import com.locapeer.crypto.CryptoUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReactionEventsTest {
    private val author = "a".repeat(64)
    private val recipient = "b".repeat(64)

    @Test fun `repeated reactions in the same second have different ids`() {
        val crypto = CryptoUtils()
        val content = """{"targetId":"m","emoji":"👍","reactedAt":1700000000500}"""
        val first = buildReactionEvent(author, recipient, content, crypto, createdAt = 1_700_000_000L)
        val second = buildReactionEvent(author, recipient, content, crypto, createdAt = 1_700_000_000L)

        assertNotEquals(first.id, second.id)
        val firstNonce = first.tags.single { it.first() == "nonce" }.get(1)
        val secondNonce = second.tags.single { it.first() == "nonce" }.get(1)
        assertTrue(firstNonce.isNotBlank())
        assertNotEquals(firstNonce, secondNonce)
    }

    @Test fun `sender milliseconds order reactions within one second`() {
        val sec = 1_700_000_000L
        val first = reactionOrderingTime(sec, sec * 1000L + 100L)
        val second = reactionOrderingTime(sec, sec * 1000L + 900L)
        assertTrue(second > first)
    }

    @Test fun `older releases without milliseconds and untrusted times use the event time`() {
        val sec = 1_700_000_000L
        assertEquals(sec * 1000L, reactionOrderingTime(sec, 0L))
        assertEquals(sec * 1000L, reactionOrderingTime(sec, sec * 1000L + 5_000L))
        assertEquals(sec * 1000L, reactionOrderingTime(sec, sec * 1000L - 5_000L))
    }
}

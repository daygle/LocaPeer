package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Decides whether a queued event is deleted or kept, so the two failures must not be mixed up. */
class WrapOutcomeTest {
    private val me = "a".repeat(64)
    private val contact = "b".repeat(64)
    private val keypair = "c".repeat(64) to me

    private fun event(author: String = me, tags: List<List<String>> = listOf(listOf("p", contact))) =
        NostrEvent(
            id = "d".repeat(64), pubkey = author, createdAt = 1L, kind = NostrEventKind.ENCRYPTED_DM,
            tags = tags, content = "hello", sig = ""
        )

    private val failIfWrapped: (String, String) -> NostrEvent = { _, _ -> error("must not wrap") }

    @Test
    fun `a key that can't be read right now is not a reason to drop the event`() {
        assertEquals(WrapOutcome.KeyUnavailable, wrapOutcome(event(), null, failIfWrapped))
    }

    @Test
    fun `an event with no recipient or from a previous identity can never be sent`() {
        assertEquals(WrapOutcome.Impossible, wrapOutcome(event(tags = emptyList()), keypair, failIfWrapped))
        assertEquals(WrapOutcome.Impossible, wrapOutcome(event(author = contact), keypair, failIfWrapped))
    }

    @Test
    fun `an event that can't be encrypted is dropped instead of blocking the ones behind it`() {
        val outcome = wrapOutcome(event(), keypair) { _, _ -> throw IllegalArgumentException("too large") }
        assertEquals(WrapOutcome.Impossible, outcome)
    }

    @Test
    fun `a sendable event is wrapped for its recipient with this device's key`() {
        val wrapped = event()
        val outcome = wrapOutcome(event(), keypair) { recipient, privHex ->
            assertEquals(contact, recipient)
            assertEquals(keypair.first, privHex)
            wrapped
        }
        assertTrue(outcome is WrapOutcome.Ready && outcome.wrap === wrapped)
    }
}

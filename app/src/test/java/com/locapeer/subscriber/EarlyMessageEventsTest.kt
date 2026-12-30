package com.locapeer.subscriber

import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import org.junit.Assert.assertEquals
import org.junit.Test

class EarlyMessageEventsTest {
    private fun edit(text: String, signer: String = "alex") = NostrEvent(
        id = text, pubkey = signer, createdAt = 1L, kind = NostrEventKind.MESSAGE_EDIT, tags = emptyList(), content = text
    )

    private fun reaction(emoji: String, signer: String = "alex") = NostrEvent(
        id = emoji, pubkey = signer, createdAt = 1L, kind = NostrEventKind.MESSAGE_REACTION, tags = emptyList(), content = emoji
    )

    private fun List<NostrEvent>.texts() = map { it.content }

    @Test fun `an event is handed out once, and only for its own message`() {
        val early = EarlyMessageEvents()
        early.hold(edit("a"), null, "m1", 1)
        early.hold(edit("b"), "circle", "m1", 1)
        assertEquals(emptyList<String>(), early.take(null, "m2").texts())
        assertEquals(listOf("a"), early.take(null, "m1").texts())
        assertEquals(emptyList<String>(), early.take(null, "m1").texts())
        assertEquals(listOf("b"), early.take("circle", "m1").texts())
    }

    @Test fun `only the newest of one signer is kept`() {
        val early = EarlyMessageEvents()
        early.hold(edit("newer"), null, "m", 2)
        early.hold(edit("older"), null, "m", 1)
        early.hold(edit("sam's", signer = "sam"), null, "m", 1)
        assertEquals(listOf("newer", "sam's"), early.take(null, "m").texts())
    }

    @Test fun `the oldest arrivals go when there are too many`() {
        val early = EarlyMessageEvents(maxEvents = 2)
        listOf("m1", "m2", "m3").forEach { early.hold(edit(it), null, it, 1) }
        assertEquals(emptyList<String>(), early.take(null, "m1").texts())
        assertEquals(listOf("m3"), early.take(null, "m3").texts())
    }

    @Test fun `the text held is bounded, and released again`() {
        val early = EarlyMessageEvents(maxChars = 10)
        early.hold(edit("123456"), null, "m1", 1)
        early.hold(edit("abcdef"), null, "m2", 1)
        assertEquals(emptyList<String>(), early.take(null, "m1").texts())
        assertEquals(listOf("abcdef"), early.take(null, "m2").texts())
        early.hold(edit("x".repeat(11)), null, "m3", 1)
        assertEquals(emptyList<String>(), early.take(null, "m3").texts())
        early.hold(edit("0123456789"), null, "m4", 1)
        assertEquals(listOf("0123456789"), early.take(null, "m4").texts())
    }

    @Test fun `only the newest early reaction of one signer is kept`() {
        val early = EarlyMessageEvents()
        early.hold(reaction("newer"), null, "m", 2)
        early.hold(reaction("older"), null, "m", 1)
        early.hold(reaction("sam's", signer = "sam"), null, "m", 1)
        assertEquals(listOf("newer", "sam's"), early.take(null, "m").texts())
    }
}

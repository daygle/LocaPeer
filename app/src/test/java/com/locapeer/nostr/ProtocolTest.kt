package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private fun event(vararg tags: List<String>) = NostrEvent(
        id = "0".repeat(64), pubkey = "a".repeat(64), createdAt = 1L,
        kind = NostrEventKind.HEARTBEAT, tags = tags.toList(), content = "", sig = ""
    )

    @Test
    fun `application events get the tag, envelopes and AUTH do not`() {
        val p = listOf("p", "b".repeat(64))
        assertEquals(listOf(p, listOf("lp", "$LOCAPEER_PROTOCOL", "$LOCAPEER_MIN_READ_PROTOCOL")),
            withProtocolTag(NostrEventKind.ENCRYPTED_DM, listOf(p)))
        for (kind in listOf(NostrEventKind.SEAL, NostrEventKind.GIFT_WRAP,
                NostrEventKind.EPHEMERAL_GIFT_WRAP, NostrEventKind.CLIENT_AUTH)) {
            assertEquals(listOf(p), withProtocolTag(kind, listOf(p)))
        }
        // Never added twice.
        val tagged = withProtocolTag(NostrEventKind.HEARTBEAT, listOf(p))
        assertEquals(tagged, withProtocolTag(NostrEventKind.HEARTBEAT, tagged))
    }

    @Test
    fun `the declared protocol is read, and anything missing or malformed means protocol 2`() {
        assertEquals(ProtocolInfo(5, 3), protocolOf(event(listOf("lp", "5", "3", "future-field"))))
        val default = ProtocolInfo(2, 2)
        assertEquals(default, protocolOf(event()))
        assertEquals(default, protocolOf(event(listOf("lp"))))
        assertEquals(default, protocolOf(event(listOf("lp", "x", "2"))))
        assertEquals(default, protocolOf(event(listOf("lp", "3", "4"))))
        assertEquals(default, protocolOf(event(listOf("lp", "0", "0"))))
        assertEquals(default, protocolOf(event(listOf("lp", "99999999999", "2"))))
    }

    @Test
    fun `compatibility is judged against this release in both directions`() {
        assertTrue(ProtocolInfo(LOCAPEER_PROTOCOL, LOCAPEER_MIN_READ_PROTOCOL).readableByUs)
        assertTrue(ProtocolInfo(LOCAPEER_PROTOCOL, LOCAPEER_MIN_READ_PROTOCOL).readsUs)
        // Protocol 2 releases and this one read each other.
        assertTrue(ProtocolInfo(2, 2).readableByUs)
        assertTrue(ProtocolInfo(2, 2).readsUs)
        assertTrue(LOCAPEER_MIN_READ_PROTOCOL <= 2)
        // A newer sender that still reads us.
        assertTrue(ProtocolInfo(LOCAPEER_PROTOCOL + 1, LOCAPEER_PROTOCOL).readsUs)
        // A newer sender that dropped our protocol.
        assertFalse(ProtocolInfo(LOCAPEER_PROTOCOL + 2, LOCAPEER_PROTOCOL + 1).readsUs)
        // An older sender than we can read.
        assertFalse(ProtocolInfo(LOCAPEER_MIN_READ_PROTOCOL - 1, 1).readableByUs)
    }
}

package com.locapeer.invite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteValidationTest {

    @Test
    fun `an ordinary invite fits the size cap`() {
        val invite = """{"p":"${"a".repeat(64)}","n":"Alice","r":"wss://relay.example","d":"${"a".repeat(64)}"}"""
        assertTrue(isAcceptableInviteLength(invite))
        assertTrue(invite.length < MAX_INVITE_JSON_CHARS)
    }

    @Test
    fun `an invite past the cap is refused at the boundary`() {
        assertTrue(isAcceptableInviteLength("a".repeat(MAX_INVITE_JSON_CHARS)))
        assertFalse(isAcceptableInviteLength("a".repeat(MAX_INVITE_JSON_CHARS + 1)))
    }

    @Test
    fun `the base64 bound covers the decoded invite with padding`() {
        // Anything the JSON cap accepts must also pass the link cap, and a longer parameter
        // is refused before the decoder runs.
        assertTrue(MAX_INVITE_LINK_DATA_CHARS > MAX_INVITE_JSON_CHARS)
        assertTrue(MAX_INVITE_LINK_DATA_CHARS >= (MAX_INVITE_JSON_CHARS + 2) / 3 * 4)
    }

    @Test
    fun `a secure relay URL is kept without its trailing slashes`() {
        assertEquals("wss://relay.example", inviteRelayUrlOrNull("wss://relay.example/"))
        assertEquals("wss://relay.example/nostr", inviteRelayUrlOrNull("wss://relay.example/nostr"))
    }

    @Test
    fun `an inbound peer relay is stored only when the client can open it`() {
        assertEquals("wss://relay.example", peerRelayUrlOrEmpty("wss://relay.example/"))
        // These would never connect, so the contact keeps no relay instead of a dead one.
        assertEquals("", peerRelayUrlOrEmpty("http://relay.example"))
        assertEquals("", peerRelayUrlOrEmpty("ws://relay.example"))
        assertEquals("", peerRelayUrlOrEmpty("relay.example"))
        assertEquals("", peerRelayUrlOrEmpty("wss://relay.example/" + "a".repeat(3_000)))
        assertEquals("", peerRelayUrlOrEmpty(""))
    }

    @Test
    fun `a relay URL that cannot connect is refused`() {
        for (bad in listOf(
            "",
            "   ",
            "relay.example",
            "http://relay.example",
            "ws://relay.example",
            "wss://",
            "wss://relay.example:65536",
            "wss://relay.example:0",
            "wss://relay.example/" + "a".repeat(3_000),
        )) {
            assertNull("expected a refusal for '$bad'", inviteRelayUrlOrNull(bad))
        }
    }
}

package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelaySelectionTest {

    @Test
    fun `only secure websocket urls with a host are accepted`() {
        assertTrue(isValidRelayUrl("wss://relay.example"))
        assertTrue(isValidRelayUrl("WSS://relay.example/path"))
        // Cleartext and plain http(s) targets are refused, as is anything without a host.
        assertFalse(isValidRelayUrl("ws://relay.example"))
        assertFalse(isValidRelayUrl("https://relay.example"))
        assertFalse(isValidRelayUrl("relay.example"))
        assertFalse(isValidRelayUrl("wss:///path"))
        assertFalse(isValidRelayUrl(""))
    }

    @Test
    fun `an over-long url is refused`() {
        assertTrue(isValidRelayUrl("wss://relay.example/" + "a".repeat(2_000)))
        assertFalse(isValidRelayUrl("wss://relay.example/" + "a".repeat(4_000)))
    }

    @Test
    fun `own relays win the slots and the set is capped`() {
        val own = listOf("wss://own-a.example", "wss://own-b.example")
        val peers = List(100) { "wss://peer-$it.example" }
        val picked = selectLiveRelayUrls(own, peers)
        assertEquals(MAX_LIVE_RELAYS, picked.size)
        assertEquals(own, picked.take(own.size))
    }

    @Test
    fun `a direct connection request gets no slot once the cap is reached`() {
        assertTrue(hasRelaySlot(0))
        assertTrue(hasRelaySlot(MAX_LIVE_RELAYS - 1))
        assertFalse(hasRelaySlot(MAX_LIVE_RELAYS))
        assertFalse(hasRelaySlot(MAX_LIVE_RELAYS + 10))
    }

    @Test
    fun `invalid and duplicate relays are dropped`() {
        val picked = selectLiveRelayUrls(
            listOf("wss://relay.example/", "ws://cleartext.example"),
            listOf("wss://relay.example", "wss://peer.example")
        )
        assertEquals(listOf("wss://relay.example", "wss://peer.example"), picked)
    }
}

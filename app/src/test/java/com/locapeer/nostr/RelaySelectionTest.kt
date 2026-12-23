package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelaySelectionTest {
    @Test
    fun disabledRelaysMatchWithOrWithoutTrailingSlash() {
        val own = listOf("wss://a.example/", "wss://b.example", "wss://c.example/", "wss://c.example")
        val disabled = setOf("wss://a.example", "wss://b.example/")
        assertEquals(listOf("wss://c.example"), enabledOwnRelayUrls(own, disabled))
    }

    @Test
    fun `credentials are rejected and private paths do not reach diagnostics`() {
        assertFalse(isValidRelayUrl("wss://user:pass@relay.example"))
        assertFalse(isValidRelayUrl("wss://user@relay.example"))
        assertEquals("relay.example", relayLogHost("wss://relay.example/private?token=secret"))
    }

    @Test
    fun `backup relay lists reject corrupt entries before comma-separated storage`() {
        val urls = listOf(" wss://ok.example ", "wss://ok.example", "wss://a,b", "wss://a b",
            "wss://u:p@host.example", "ws://clear.example")
        assertEquals(listOf("wss://ok.example"), com.locapeer.settings.cleanRelayUrls(urls))
    }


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
    fun `a relay port OkHttp cannot open is refused`() {
        // java.net.URI accepts these ports, so the check must go through OkHttp's parser: a URL
        // that passes here and fails in connect() would be reconnected to forever.
        assertTrue(isValidRelayUrl("wss://relay.example:443"))
        assertTrue(isValidRelayUrl("wss://relay.example:8443/path"))
        assertFalse(isValidRelayUrl("wss://relay.example:65536"))
        assertFalse(isValidRelayUrl("wss://relay.example:0"))
        assertFalse(isValidRelayUrl("wss://relay.example:99999/path"))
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
    fun `a relay dropped only by the cap keeps its queued messages`() {
        val own = listOf("wss://own.example")
        val peers = List(MAX_LIVE_RELAYS + 3) { "wss://peer-$it.example" }
        val live = selectLiveRelayUrls(own, peers)
        val wanted = wantedRelayUrls(own, peers)

        val dropped = wanted.toSet() - live.toSet()
        assertEquals(wanted.size - MAX_LIVE_RELAYS, dropped.size)
        assertTrue(dropped.isNotEmpty())
        // Still wanted, only short of a slot: its outbox rows must survive to drain later.
        val wantedSet = wanted.toSet()
        assertTrue(relaysToPrune(wantedSet, dropped, wantedSet).isEmpty())

        // Later it leaves the wanted set while still absent from the live set.
        val gone = dropped.first()
        assertEquals(setOf(gone), relaysToPrune(wantedSet, emptyList(), wantedSet - gone))
    }

    @Test
    fun `the live set is the head of the wanted set`() {
        val own = listOf("wss://own.example", "ws://cleartext.example")
        val peers = List(MAX_LIVE_RELAYS + 3) { "wss://peer-$it.example" }
        assertEquals(wantedRelayUrls(own, peers).take(MAX_LIVE_RELAYS), selectLiveRelayUrls(own, peers))
    }

    @Test
    fun `a full set swaps in the missing configured relay in one step`() {
        // A direct connect took the last slot after relay-1 left, so the set is full and the
        // configured replacement is missing. The plan must free a slot and add it together.
        val current = (1..MAX_LIVE_RELAYS).map { "wss://relay-$it.example" }.toSet()
        val live = (2..MAX_LIVE_RELAYS).map { "wss://relay-$it.example" } + "wss://new.example"

        val plan = planRelayReconcile(current, live)

        assertEquals(listOf("wss://relay-1.example"), plan.remove)
        assertEquals(listOf("wss://new.example"), plan.add)
        assertEquals(MAX_LIVE_RELAYS, (current - plan.remove.toSet() + plan.add.toSet()).size)
    }

    @Test
    fun `a reconcile that changes nothing plans no work`() {
        val live = selectLiveRelayUrls(listOf("wss://own.example"), listOf("wss://peer.example"))
        val plan = planRelayReconcile(live, live)
        assertTrue(plan.remove.isEmpty())
        assertTrue(plan.add.isEmpty())
    }

    @Test
    fun `invalid and duplicate relays are dropped`() {
        val picked = selectLiveRelayUrls(
            listOf("wss://relay.example/", "ws://cleartext.example"),
            listOf("wss://relay.example", "wss://peer.example")
        )
        assertEquals(listOf("wss://relay.example", "wss://peer.example"), picked)
    }

    @Test
    fun `an event stays off the relays that are only here for other contacts`() {
        val owners = RelayOwners(
            own = setOf("wss://own.example"),
            byContact = mapOf("anna" to "wss://anna.example", "ben" to "wss://ben.example", "cat" to "wss://own.example")
        )
        val live = listOf("wss://own.example", "wss://anna.example", "wss://ben.example", "wss://invite.example")
        // A relay opened for an invite or an answer belongs to no contact yet, so it is kept.
        assertEquals(
            setOf("wss://own.example", "wss://anna.example", "wss://invite.example"),
            relaysFor("anna", live, owners)
        )
        // A contact on one of our own relays needs nobody else's.
        assertEquals(setOf("wss://own.example", "wss://invite.example"), relaysFor("cat", live, owners))
        // Contacts sharing a relay both use it.
        val shared = owners.copy(byContact = owners.byContact + ("dan" to "wss://anna.example"))
        assertTrue("wss://anna.example" in relaysFor("dan", live, shared))
    }

    @Test
    fun `nothing is left out when the recipient's own relay cannot be used`() {
        val owners = RelayOwners(
            own = setOf("wss://own.example"),
            byContact = mapOf("anna" to "wss://anna.example", "ben" to "wss://ben.example", "eve" to "")
        )
        val live = listOf("wss://own.example", "wss://ben.example")
        // Not live (past the connection cap), not on record, not a contact, or no recipient at all.
        for (recipient in listOf("anna", "eve", "circle member", null)) {
            assertEquals(live.toSet(), relaysFor(recipient, live, owners))
        }
    }

    @Test
    fun `one relay has one spelling`() {
        for (same in listOf("wss://Relay.Example", "WSS://relay.example/", "wss://relay.example:443", "wss://relay.example:443//")) {
            assertEquals("wss://relay.example", canonicalRelayUrl(same))
        }
        // A path or query can depend on its case, and another port is another relay.
        assertEquals("wss://relay.example/Room?Key=A", canonicalRelayUrl("wss://Relay.Example:443/Room?Key=A"))
        assertEquals("wss://relay.example:4430", canonicalRelayUrl("wss://relay.example:4430"))
        assertEquals("wss://[2001:db8::443]", canonicalRelayUrl("wss://[2001:DB8::443]"))
        assertEquals("", canonicalRelayUrl(""))
    }
}

package com.locapeer.peer

import com.locapeer.nostr.LOCAPEER_PROTOCOL
import com.locapeer.nostr.ProtocolInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolSightingsTest {
    private val key = "CD".repeat(32)
    private val newer = ProtocolInfo(LOCAPEER_PROTOCOL + 2, LOCAPEER_PROTOCOL + 1)
    private val current = ProtocolInfo(LOCAPEER_PROTOCOL, 2)
    private val usual = ProtocolInfo(2, 2)

    @Test
    fun `a contact on a protocol we can't speak to means we must update, until they say otherwise`() {
        val s = ProtocolSightings()
        assertNull(s.of(key))
        assertTrue(s.wants(key, 100, newer))
        assertEquals(ProtocolSightings.Change.PROTOCOL, s.record(key, 100, newer))
        assertEquals(setOf(key.lowercase()), s.cantReadUs())
        assertTrue(s.unreadable().isEmpty())
        // Same declaration again: only the date moves, so it is stored for after a restart.
        assertEquals(ProtocolSightings.Change.DATE, s.record(key, 110, newer))
        // An older event delivered late does not override the newer one.
        assertEquals(ProtocolSightings.Change.NONE, s.record(key, 50, current))
        assertEquals(newer, s.of(key))
        assertEquals(ProtocolSightings.Change.PROTOCOL, s.record(key, 120, current))
        assertTrue(s.cantReadUs().isEmpty())
    }

    @Test
    fun `an updated contact is recorded once, then at most hourly, until they declare something else`() {
        val s = ProtocolSightings()
        assertFalse(s.wants(key, 100, usual))
        assertTrue(s.wants(key, 200, current))
        s.record(key, 200, current)
        assertEquals(LOCAPEER_PROTOCOL, s.of(key)?.speaks)
        assertFalse(s.wants(key, 300, current))
        // An event from before that one, delivered late, changes nothing.
        assertFalse(s.wants(key, 250, usual))
        assertEquals(ProtocolSightings.Change.NONE, s.record(key, 250, usual))
        assertEquals(LOCAPEER_PROTOCOL, s.of(key)?.speaks)
        assertTrue(s.wants(key, 200 + 3600, current))
        assertEquals(ProtocolSightings.Change.DATE, s.record(key, 200 + 3600, current))
        assertFalse(s.wants(key, 200 + 3601, current))
        // Back on an older release.
        assertTrue(s.wants(key, 4000, usual))
        assertEquals(ProtocolSightings.Change.PROTOCOL, s.record(key, 4000, usual))
        assertEquals(2, s.of(key)?.speaks)
    }

    @Test
    fun `a restored declaration counts like a seen one`() {
        val s = ProtocolSightings()
        s.restore(key, 100, ProtocolInfo(1, 1))
        assertTrue(s.has(key))
        assertEquals(setOf(key.lowercase()), s.unreadable())
    }

    @Test
    fun `an older unusual declaration delivered after a usual one is not recorded`() {
        val s = ProtocolSightings()
        // Usual-protocol events are only dated, never recorded.
        assertFalse(s.wants(key, 200, usual))
        assertNull(s.of(key))
        // A newer-release event from before them, delivered late, is ignored.
        assertFalse(s.wants(key, 150, newer))
        assertEquals(ProtocolSightings.Change.NONE, s.record(key, 150, newer))
        assertTrue(s.cantReadUs().isEmpty())
        // One from after them counts.
        assertTrue(s.wants(key, 250, newer))
        assertEquals(ProtocolSightings.Change.PROTOCOL, s.record(key, 250, newer))
    }
}

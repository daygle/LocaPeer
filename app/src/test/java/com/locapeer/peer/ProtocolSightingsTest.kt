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
    private val current = ProtocolInfo(LOCAPEER_PROTOCOL, LOCAPEER_PROTOCOL)

    @Test
    fun `a contact on a protocol we can't speak to means we must update, until they say otherwise`() {
        val s = ProtocolSightings()
        assertNull(s.of(key))
        assertTrue(s.record(key, 100, newer))
        assertEquals(setOf(key.lowercase()), s.cantReadUs())
        assertTrue(s.unreadable().isEmpty())
        // Same declaration again: nothing to store.
        assertFalse(s.record(key, 110, newer))
        // An older event delivered late does not override the newer one.
        assertFalse(s.record(key, 50, current))
        assertEquals(newer, s.of(key))
        assertTrue(s.record(key, 120, current))
        assertTrue(s.cantReadUs().isEmpty())
    }

    @Test
    fun `a restored declaration counts like a seen one`() {
        val s = ProtocolSightings()
        s.restore(key, 100, ProtocolInfo(1, 1))
        assertTrue(s.has(key))
        assertEquals(setOf(key.lowercase()), s.unreadable())
    }
}

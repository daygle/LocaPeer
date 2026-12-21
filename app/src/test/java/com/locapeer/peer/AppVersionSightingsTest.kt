package com.locapeer.peer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionSightingsTest {
    private val key = "AB".repeat(32)
    private val now = 1_800_000_000L

    @Test
    fun `an old-format event marks the contact until a newer gift wrap arrives`() {
        val s = AppVersionSightings()
        assertTrue(s.sawLegacy(key, now - 60))
        assertEquals(setOf(key.lowercase()), s.outdated(now))
        // A gift wrap older than the old-format event: still on the old release then.
        assertFalse(s.sawModern(key, now - 120))
        assertEquals(setOf(key.lowercase()), s.outdated(now))
        assertTrue(s.sawModern(key, now - 30))
        assertTrue(s.outdated(now).isEmpty())
    }

    @Test
    fun `an old event delivered after the contact updated does not mark them again`() {
        val s = AppVersionSightings()
        s.sawModern(key, now - 10)
        assertFalse(s.sawLegacy(key, now - 3600))
        assertTrue(s.outdated(now).isEmpty())
        // But an old-format event newer than anything current does: they went back.
        assertTrue(s.sawLegacy(key, now - 5))
        assertEquals(setOf(key.lowercase()), s.outdated(now))
    }

    @Test
    fun `a sighting older than the notice window no longer counts`() {
        val s = AppVersionSightings()
        s.sawLegacy(key, now - OUTDATED_SIGHTING_MAX_AGE_S - 1)
        assertTrue(s.outdated(now).isEmpty())
        s.restoreLegacy(key, now - 100)
        assertEquals(setOf(key.lowercase()), s.outdated(now))
    }

    @Test
    fun `only the newest old-format event is stored`() {
        val s = AppVersionSightings()
        assertTrue(s.sawLegacy(key, now - 10))
        assertFalse(s.sawLegacy(key, now - 20))
        assertEquals(now - 10, s.legacy[key.lowercase()])
    }

    @Test
    fun `a restored current-release sighting keeps an old replayed event from marking the contact`() {
        val s = AppVersionSightings()
        s.restoreModern(key, now - 10)
        assertFalse(s.sawLegacy(key, now - 3600))
        assertTrue(s.outdated(now).isEmpty())
    }
}

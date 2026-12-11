package com.locapeer.peer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Removing the supervisor has to end supervision, pending or active. The removal callers
 * refuse an active supervisor, so in practice this covers a pending registration - the case
 * that used to leave the device "supervised" by a contact it no longer had.
 */
class PeerManagerRemovalTest {

    private val supervisor = "aa".repeat(32)
    private val other = "bb".repeat(32)

    @Test
    fun `removing a pending supervisor ends supervision`() {
        assertTrue(endsSupervisionWhenRemoved(true, supervisor, supervisor))
    }

    @Test
    fun `the supervisor comparison ignores case`() {
        assertTrue(endsSupervisionWhenRemoved(true, supervisor, "AA".repeat(32)))
    }

    @Test
    fun `removing any other contact leaves supervision alone`() {
        assertFalse(endsSupervisionWhenRemoved(true, supervisor, other))
    }

    @Test
    fun `with no supervision there is nothing to end`() {
        assertFalse(endsSupervisionWhenRemoved(false, supervisor, supervisor))
        assertFalse(endsSupervisionWhenRemoved(false, "", ""))
    }

    @Test
    fun `an empty supervisor key never matches`() {
        // No supervisor is configured: an empty id must not read as "the supervisor".
        assertFalse(endsSupervisionWhenRemoved(true, "", ""))
        assertFalse(endsSupervisionWhenRemoved(true, "", other))
        assertFalse(endsSupervisionWhenRemoved(true, supervisor, ""))
    }
}

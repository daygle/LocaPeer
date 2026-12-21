package com.locapeer.nostr

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A retry that was already running when a contact was removed must not put the event back in the
 * outbox. The check runs on the stored frame, so the tests use the compact JSON the outbox holds.
 */
class RemovedRecipientsTest {

    private val key = "ab".repeat(32)
    private val otherKey = "cd".repeat(32)

    private fun recipients() = RemovedRecipients(
        exemptKinds = setOf(
            NostrEventKind.PEER_REMOVED,
            NostrEventKind.DELETE_MY_MESSAGES,
            NostrEventKind.DELETE_MY_LOCATION
        )
    )

    private fun frame(kind: Int, vararg tags: String) =
        """["EVENT",{"id":"${"0".repeat(64)}","kind":$kind,"tags":[${tags.joinToString(",")}]}]"""

    private fun peerTag(hex: String) = """["p","$hex"]"""

    @Test
    fun `an event for a removed contact is dropped`() {
        val set = recipients()
        set.remove(key)
        assertEquals(setOf(key), set.matchedIn(frame(4, peerTag(key))))
    }

    @Test
    fun `the stored tag and the removal are matched without case`() {
        val set = recipients()
        set.remove(key.uppercase())
        assertEquals(setOf(key), set.matchedIn(frame(4, peerTag(key))))
    }

    @Test
    fun `an event for a contact that is still here is kept`() {
        val set = recipients()
        set.remove(otherKey)
        assertTrue(set.matchedIn(frame(4, peerTag(key))).isEmpty())
    }

    @Test
    fun `the removal notice and the deletion requests stay queued`() {
        val set = recipients()
        set.remove(key)
        assertTrue(set.matchedIn(frame(NostrEventKind.PEER_REMOVED, peerTag(key))).isEmpty())
        assertTrue(set.matchedIn(frame(NostrEventKind.DELETE_MY_MESSAGES, peerTag(key))).isEmpty())
        assertTrue(set.matchedIn(frame(NostrEventKind.DELETE_MY_LOCATION, peerTag(key))).isEmpty())
    }

    @Test
    fun `a contact added again is queued for once more`() = runBlocking {
        val set = recipients()
        set.remove(key)
        assertFalse(set.blocks(frame(4, peerTag(key))) { it == key })
        assertTrue(set.matchedIn(frame(4, peerTag(key))).isEmpty())
    }

    @Test
    fun `a shared event stays blocked until all removed recipients are added again`() = runBlocking {
        val set = recipients()
        set.remove(key)
        set.remove(otherKey)
        val shared = frame(9, peerTag(key), peerTag(otherKey))

        assertTrue(set.blocks(shared) { it == key })
        assertFalse(set.blocks(shared) { it == key || it == otherKey })
    }

    @Test
    fun `only a real recipient tag counts`() {
        val set = recipients()
        set.remove(key)
        // Right shape, but not hex.
        assertTrue(set.matchedIn(frame(4, peerTag("zz".repeat(32)))).isEmpty())
        // Right tag shape and hex, but for someone else.
        assertTrue(set.matchedIn(frame(4, peerTag(otherKey))).isEmpty())
        // The key inside the content is not a tag.
        assertTrue(set.matchedIn("""["EVENT",{"kind":4,"content":"$key","tags":[]}]""").isEmpty())
    }

    @Test
    fun `a tag or kind written inside the plaintext content cannot match`() {
        val set = recipients()
        set.remove(key)
        // JSON escapes every quote in the content, so text shaped like a tag or a kind marker
        // never appears unescaped in the stored frame.
        val content = JsonPrimitive("""{"kind":${NostrEventKind.PEER_REMOVED},"tags":[${peerTag(key)}]}""")
        val stored = """["EVENT",{"kind":4,"content":$content,"tags":[${peerTag(otherKey)}]}]"""
        assertTrue(set.matchedIn(stored).isEmpty())
    }

    @Test
    fun `one removed member of a shared event drops it`() {
        val set = recipients()
        set.remove(key)
        assertEquals(setOf(key), set.matchedIn(frame(9, peerTag(otherKey), peerTag(key))))
    }
}

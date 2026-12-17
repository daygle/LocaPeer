package com.locapeer.messaging

import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageEditsTest {
    private val author = "a".repeat(64)
    private val other = "b".repeat(64)
    private val eventId = "c".repeat(64)

    private fun received(
        sender: String = author,
        contentType: String = MessageType.TEXT,
        groupId: String? = null
    ) = MessageEntity(
        id = eventId, peerId = groupId ?: sender, senderPublicKeyHex = sender, content = "hi",
        timestamp = 1L, isMine = false, nostrEventId = eventId, groupId = groupId,
        contentType = contentType
    )

    @Test fun `only plain bounded text with a bounded id is an acceptable edit`() {
        assertTrue(isAcceptableEdit(eventId, "fixed typo", 100))
        assertFalse(isAcceptableEdit("", "text", 100))
        assertFalse(isAcceptableEdit("x".repeat(MAX_MESSAGE_ID_CHARS + 1), "text", 100))
        assertFalse(isAcceptableEdit(eventId, "   ", 100))
        assertFalse(isAcceptableEdit(eventId, "x".repeat(101), 100))
        val media = MediaWire.encode(MediaMessage(kind = MediaKind.IMAGE, data = "YWJj"))
        assertFalse(isAcceptableEdit(eventId, media, Int.MAX_VALUE))
        val group = GroupWire.encode(
            GroupMessage("12345678-1234-1234-1234-123456789abc", "F", listOf(author), "x")
        )
        assertFalse(isAcceptableEdit(eventId, group, Int.MAX_VALUE))
    }

    @Test fun `an edit changes only the signer's own received text`() {
        assertTrue(isEditableBySigner(received(), author))
        assertFalse(isEditableBySigner(received(), other))
        assertFalse(isEditableBySigner(received(contentType = MessageType.IMAGE), author))
        assertFalse(isEditableBySigner(received().copy(isMine = true), author))
    }

    @Test fun `event ids are 64 lowercase hex`() {
        assertTrue(isEventIdHex(eventId))
        assertFalse(isEventIdHex(eventId.uppercase()))
        assertFalse(isEventIdHex(eventId.drop(1)))
        assertFalse(isEventIdHex("g".repeat(64)))
    }

    @Test fun `messages are addressed by event id in 1to1 and logical id in circles`() {
        assertEquals(eventId, wireMessageId(received()))
        val gid = "12345678-1234-1234-1234-123456789abc"
        val ownCircle = received(groupId = gid).copy(id = "mid-1", isMine = true, nostrEventId = "")
        assertEquals("mid-1", wireMessageId(ownCircle))
        val theirCircle = received(groupId = gid).copy(remoteMessageId = "mid-2")
        assertEquals("mid-2", wireMessageId(theirCircle))
        // A circle message from a client that predates logical ids cannot be addressed.
        assertNull(wireMessageId(received(groupId = gid)))
    }

    @Test fun `only own addressable text that is not a location pin can be edited`() {
        val mine = received().copy(isMine = true, senderPublicKeyHex = other)
        assertTrue(canEditMessage(mine, isLocationPin = false))
        assertFalse(canEditMessage(mine, isLocationPin = true))
        assertFalse(canEditMessage(received(), isLocationPin = false))
        assertFalse(canEditMessage(mine.copy(contentType = MessageType.FILE), isLocationPin = false))
        assertFalse(canEditMessage(mine.copy(nostrEventId = ""), isLocationPin = false))
    }

    @Test fun `edits within one second are ordered by the author's millisecond time`() {
        val sec = 1_700_000_000L
        val first = editOrderingTime(sec, sec * 1000 + 100)
        val second = editOrderingTime(sec, sec * 1000 + 600)
        assertTrue(second > first)
        // Read just before the event time crossed into the next second.
        assertEquals(sec * 1000 - 1, editOrderingTime(sec, sec * 1000 - 1))
        // Missing or far from the signed time: the signed time alone decides.
        assertEquals(sec * 1000, editOrderingTime(sec, 0L))
        assertEquals(sec * 1000, editOrderingTime(sec, sec * 1000 + 5_000))
        assertEquals(sec * 1000, editOrderingTime(sec, sec * 1000 - 5_000))
    }
}

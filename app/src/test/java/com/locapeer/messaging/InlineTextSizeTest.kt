package com.locapeer.messaging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineTextSizeTest {
    private val limit = 216 * 1024

    @Test
    fun countsJsonEscapedUtf8BytesIncludingTheQuotes() {
        // JSON adds two quote characters around the content.
        val ascii = "x".repeat(limit - 2)
        assertTrue(fitsInlineTextMessage(ascii))
        assertFalse(fitsInlineTextMessage(ascii + "x"))
    }

    @Test
    fun countsMultiByteCharactersByTheirUtf8Size() {
        // Each emoji is 4 UTF-8 bytes.
        val emoji = "🙂".repeat((limit - 2) / 4)
        assertTrue(fitsInlineTextMessage(emoji))
        assertFalse(fitsInlineTextMessage(emoji + "🙂"))
    }

    @Test
    fun escapingCanPushTextOverTheLimit() {
        // Each quote becomes \" on the wire: twice its raw size.
        assertTrue(fitsInlineTextMessage("\"".repeat((limit - 2) / 2)))
        assertFalse(fitsInlineTextMessage("\"".repeat(limit / 2)))
    }
}

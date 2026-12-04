package com.locapeer.messaging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineTextSizeTest {
    @Test
    fun checksUtf8BytesAtTheEncryptionBucketBoundary() {
        val ascii = "x".repeat(320 * 1024)
        val emoji = "🙂".repeat(80 * 1024)
        assertTrue(fitsInlineTextMessage(ascii))
        assertTrue(fitsInlineTextMessage(emoji))
        assertFalse(fitsInlineTextMessage(ascii + "x"))
        assertFalse(fitsInlineTextMessage(emoji + "x"))
    }
}

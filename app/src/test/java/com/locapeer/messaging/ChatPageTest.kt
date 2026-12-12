package com.locapeer.messaging

import com.locapeer.data.entity.MessageEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPageTest {
    @Test fun exactPageDoesNotLoadAgain() = runBlocking {
        val rows = (0..CHAT_PAGE_SIZE).map {
            MessageEntity(it.toString(), "peer", "peer", "text", it.toLong(), false)
        }
        val page = flowOf(rows).chatPage(CHAT_PAGE_SIZE).first()
        assertTrue(page.hasOlder)
        assertEquals(rows.drop(1), page.messages)
        val full = flowOf(rows.drop(1)).chatPage(CHAT_PAGE_SIZE).first()
        assertFalse(full.hasOlder)
        assertEquals(page.messages, full.messages)
    }
}

package com.locapeer.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageMediaTest {
    @Test fun `names in any script keep their letters and extension`() {
        assertEquals("Отчёт за май.pdf", safeAttachmentName("Отчёт за май.pdf"))
        assertEquals("会议记录.pdf", safeAttachmentName("会议记录.pdf"))
        assertEquals("notes-1_a.txt", safeAttachmentName("notes-1_a.txt"))
    }

    @Test fun `paths, control and direction characters cannot get through`() {
        assertEquals("passwd", safeAttachmentName("../../etc/passwd"))
        assertEquals("evil.pdf", safeAttachmentName("C:\\dir\\evil.pdf"))
        assertEquals("a_fdp.exe", safeAttachmentName("a\u202Efdp.exe"))
        assertEquals("a_b.txt", safeAttachmentName("a\u0000b.txt"))
        listOf(null, "", "..", "/", "...").forEach { assertEquals("attachment", safeAttachmentName(it)) }
    }

    @Test fun `long names fit the file system and keep the extension`() {
        val name = safeAttachmentName("会".repeat(120) + ".pdf")
        assertTrue(name.toByteArray().size <= 200)
        assertTrue(name.endsWith("会.pdf"))
    }

    private val url = "https://www.openstreetmap.org/?mlat=1.0&mlon=2.0"
    private fun caption(content: String): String? {
        val start = content.indexOf(url)
        return locationCaption(content, start until start + url.length, "My current location: ")
    }

    @Test fun `a location sent by the app itself has no caption`() {
        assertNull(caption("My current location: $url"))
        assertNull(caption(url))
    }

    @Test fun `words sent with a location are kept`() {
        assertEquals("Meet me here at 6", caption("Meet me here at 6 $url"))
        assertEquals("see you there", caption("$url\nsee you there"))
        assertEquals("Meet at $url at 6", caption("Meet at $url at 6"))
    }
}

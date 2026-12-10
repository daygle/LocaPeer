package com.locapeer.messaging

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewerSafeMimeTypeTest {
    @Test fun `media and document types pass through`() {
        assertEquals("image/jpeg", viewerSafeMimeType("image/jpeg"))
        assertEquals("audio/mp4", viewerSafeMimeType("Audio/MP4"))
        assertEquals("application/pdf", viewerSafeMimeType("application/pdf; charset=binary"))
        assertEquals("text/plain", viewerSafeMimeType("text/plain"))
    }

    @Test fun `risky or unknown types fall back to octet-stream`() {
        val fallback = "application/octet-stream"
        assertEquals(fallback, viewerSafeMimeType("application/vnd.android.package-archive"))
        assertEquals(fallback, viewerSafeMimeType("text/x-vcard"))
        assertEquals(fallback, viewerSafeMimeType("image/svg+xml"))
        assertEquals(fallback, viewerSafeMimeType("text/html"))
        assertEquals(fallback, viewerSafeMimeType(""))
        assertEquals(fallback, viewerSafeMimeType(null))
    }
}

package com.locapeer.messaging

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaWireTest {
    private val file = MediaMessage(MediaKind.FILE, "YQ==", filename = "notes.pdf", mimeType = "application/pdf")

    private fun legacyEnvelope(message: MediaMessage) =
        "\u0001LPM1" + Json.encodeToString(MediaMessage.serializer(), message)

    @Test
    fun longNamesKeepTheirAttachmentAndExtensionInBothDirections() {
        val long = file.copy(filename = "n".repeat(116) + "more.pdf", mimeType = "m".repeat(121))
        val expected = file.copy(filename = "n".repeat(116) + ".pdf", mimeType = "application/octet-stream")
        assertEquals(expected, MediaWire.decode(legacyEnvelope(long)))
        assertEquals(MediaWire.encode(expected), MediaWire.encode(long))
        assertEquals(file, MediaWire.decode(MediaWire.encode(file)))
    }

    @Test
    fun invalidMediaIsRejected() {
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(kind = "video"))))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(durationMs = -1))))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(data = "A".repeat(400_004)))))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(data = ""))))
    }
}

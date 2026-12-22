package com.locapeer.messaging

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun durationBoundIsInclusive() {
        val voice = MediaMessage(MediaKind.AUDIO, "YQ==", durationMs = 3_600_000L)
        assertEquals(voice, MediaWire.decode(legacyEnvelope(voice)))
        assertNull(MediaWire.decode(legacyEnvelope(voice.copy(durationMs = 3_600_001L))))
        assertNull(MediaWire.decode(legacyEnvelope(voice.copy(durationMs = Long.MAX_VALUE))))
    }

    @Test
    fun invalidMediaIsRejected() {
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(kind = "video"))))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(durationMs = -1))))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(data = "A".repeat(400_004)))))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(data = ""))))
    }

    @Test
    fun captionTravelsWithTheAttachmentAndIsBounded() {
        val captioned = file.copy(caption = "Read this")
        assertEquals(captioned, MediaWire.decode(MediaWire.encode(captioned)))
        assertEquals("📎 Read this", MediaWire.captionPreview(captioned))
        assertEquals("📷 Hi", MediaWire.captionPreview(MediaMessage(MediaKind.IMAGE, "YQ==", caption = "Hi")))
        assertNull(MediaWire.captionPreview(file))
        assertNull(MediaWire.decode(legacyEnvelope(file.copy(caption = "  ")))?.caption)
        val long = MediaWire.decode(legacyEnvelope(file.copy(caption = "x".repeat(5000))))
        assertEquals(MediaWire.MAX_CAPTION_CHARS, long?.caption?.length)
    }

    @Test
    fun theLargestPhotoStillFitsWithTheLongestCaption() {
        val photo = MediaMessage(
            MediaKind.IMAGE, "A".repeat(150 * 1024 / 3 * 4), caption = "\"".repeat(MediaWire.MAX_CAPTION_CHARS)
        )
        val key = "a".repeat(64)
        val group = GroupMessage(
            gid = "00000000-0000-0000-0000-000000000000", gname = "n".repeat(GroupWire.MAX_CIRCLE_NAME_CHARS),
            members = List(MediaWire.MAX_CAPTION_CIRCLE + 1) { key }, text = MediaWire.encode(photo),
            creator = key, cver = Long.MAX_VALUE, csig = "a".repeat(128), mid = "m".repeat(36)
        )
        assertTrue(fitsInlineTextMessage(MediaWire.encode(photo)))
        assertTrue(fitsInlineTextMessage(GroupWire.encode(group)))
    }
}

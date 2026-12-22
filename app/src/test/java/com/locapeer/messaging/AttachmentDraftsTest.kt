package com.locapeer.messaging

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
class AttachmentDraftsTest {
    private val own = "com.locapeer"

    private fun share(uri: String?, type: String, text: String? = null) =
        sharedDraftOf(
            Intent(Intent.ACTION_SEND).setType(type).apply {
                if (uri != null) putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
                if (text != null) putExtra(Intent.EXTRA_TEXT, text)
            },
            own
        )

    @Test fun `shared text, photos and files are accepted`() {
        assertEquals(AttachmentDraft(null, false, "https://example.com"), share(null, "text/plain", "https://example.com"))
        val photo = share("content://media/external/images/1", "image/png", "hi")!!
        assertTrue(photo.isImage)
        assertEquals("hi", photo.text)
        assertEquals(false, share("content://files/1", "application/pdf")!!.isImage)
        assertEquals(false, share("content://files/1", "image/svg+xml")!!.isImage)
    }

    @Test fun `another app cannot name this app's own or raw files`() {
        assertNull(share("content://com.locapeer.fileprovider/attachments/open-1/a.pdf", "image/png"))
        assertNull(share("content://0@com.locapeer.fileprovider/camera/a.jpg", "image/png"))
        assertNull(share("file:///data/data/com.locapeer/databases/db", "*/*", "text"))
        assertNull(share(null, "text/plain", "  "))
        assertNull(sharedDraftOf(Intent(Intent.ACTION_VIEW), own))
    }

    @Test fun `shared content goes only to the chosen conversation, once`() {
        val drafts = AttachmentDrafts()
        val draft = AttachmentDraft(null, false, "hello")
        drafts.receiveShared(draft)
        assertTrue(drafts.drafts.value.isEmpty())
        drafts.assignShared("alice")
        assertEquals(mapOf("alice" to draft), drafts.drafts.value)
        drafts.remove("alice")
        drafts.assignShared("bob")
        assertTrue(drafts.drafts.value.isEmpty())
    }

    @Test fun `cancelled shares are forgotten`() {
        val drafts = AttachmentDrafts()
        drafts.receiveShared(AttachmentDraft(null, false, "hello"))
        drafts.discardShared()
        drafts.assignShared("alice")
        assertTrue(drafts.drafts.value.isEmpty())
    }

    @Test fun `unsent text is kept per conversation until it is sent`() {
        val drafts = AttachmentDrafts()
        drafts.setTypedText("alice", "half a mess")
        assertEquals("half a mess", drafts.typedText("alice"))
        assertEquals("", drafts.typedText("bob"))
        drafts.setTypedText("alice", "")
        assertEquals("", drafts.typedText("alice"))
    }
}

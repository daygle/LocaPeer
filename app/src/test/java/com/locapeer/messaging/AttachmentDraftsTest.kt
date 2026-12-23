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
        assertEquals(AttachmentDraft(emptyList(), "https://example.com"), share(null, "text/plain", "https://example.com"))
        val photo = share("content://media/external/images/1", "image/png", "hi")!!
        assertTrue(photo.attachments.single().isImage)
        assertEquals("hi", photo.text)
        assertEquals(false, share("content://files/1", "application/pdf")!!.attachments.single().isImage)
        assertEquals(false, share("content://files/1", "image/svg+xml")!!.attachments.single().isImage)
    }

    @Test fun `another app cannot name this app's own or raw files`() {
        assertNull(share("content://com.locapeer.fileprovider/attachments/open-1/a.pdf", "image/png"))
        assertNull(share("content://0@com.locapeer.fileprovider/camera/a.jpg", "image/png"))
        assertNull(share("file:///data/data/com.locapeer/databases/db", "*/*", "text"))
        assertNull(share(null, "text/plain", "  "))
        assertNull(sharedDraftOf(Intent(Intent.ACTION_VIEW), own))
    }

    private fun shareAll(uris: List<String>, type: String, typeOf: (Uri) -> String? = { null }) =
        sharedDraftOf(
            Intent(Intent.ACTION_SEND_MULTIPLE).setType(type)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.map { Uri.parse(it) }))
                .putExtra(Intent.EXTRA_TEXT, "trip"),
            own, typeOf
        )

    @Test fun `several photos and files are shared in order, each by its own type`() {
        val draft = shareAll(listOf("content://a/1", "content://a/2"), "*/*") {
            if (it.lastPathSegment == "1") "image/jpeg" else "application/pdf"
        }!!
        assertEquals(
            listOf(Attachment(Uri.parse("content://a/1"), true), Attachment(Uri.parse("content://a/2"), false)),
            draft.attachments
        )
        assertEquals("trip", draft.text)
        assertEquals(false, draft.isCut)
        // An app that doesn't answer leaves the type of the whole share.
        assertTrue(shareAll(listOf("content://a/1", "content://a/2"), "image/*")!!.attachments.all { it.isImage })
    }

    @Test fun `picked items are kept once each, up to the limit`() {
        fun pick(vararg names: String) = attachmentDraftOf(names.map { Attachment(Uri.parse("content://a/$it"), true) })
        val twice = pick("1", "2", "1")
        assertEquals(listOf("1", "2"), twice.attachments.map { it.uri.lastPathSegment })
        assertEquals(false, twice.isCut)
        val full = Array(MAX_SHARED_ATTACHMENTS) { "$it" }
        assertEquals(false, pick(*full).isCut)
        val over = pick(*full, "more")
        assertEquals(full.toList(), over.attachments.map { it.uri.lastPathSegment })
        assertTrue(over.isCut)
    }

    @Test fun `one photo in a share that names no type is still a photo`() {
        val several = shareAll(listOf("content://a/1"), "*/*") { "image/jpeg" }!!
        assertTrue(several.attachments.single().isImage)
        val one = Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://a/1"))
        assertTrue(sharedDraftOf(one, own) { "image/jpeg" }!!.attachments.single().isImage)
        assertEquals(false, sharedDraftOf(one, own)!!.attachments.single().isImage)
    }

    @Test fun `a share of several leaves out this app's own files and says when it was cut`() {
        val mixed = shareAll(listOf("content://com.locapeer.fileprovider/camera/a.jpg", "content://a/1"), "image/*")!!
        assertEquals(listOf("content://a/1"), mixed.attachments.map { it.uri.toString() })
        assertNull(shareAll(listOf("content://com.locapeer.fileprovider/camera/a.jpg", "file:///a"), "image/*"))
        val many = shareAll((1..15).map { "content://a/$it" }, "image/*")!!
        assertEquals(MAX_SHARED_ATTACHMENTS, many.attachments.size)
        assertTrue(many.isCut)
    }

    @Test fun `shared content goes only to the chosen conversation, once`() {
        val drafts = AttachmentDrafts()
        val draft = AttachmentDraft(emptyList(), "hello")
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
        drafts.receiveShared(AttachmentDraft(emptyList(), "hello"))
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

    @Test fun `a caption that comes back leaves newly picked attachments alone`() {
        val drafts = AttachmentDrafts()
        val picked = attachmentDraftOf(listOf(Attachment(Uri.parse("content://a/1"), true)))
        drafts.put("alice", picked)
        drafts.returnText("alice", "first")
        drafts.returnText("alice", "second")
        assertEquals(mapOf("alice" to picked), drafts.drafts.value)
        assertEquals("first\nsecond", drafts.takeReturned("alice"))
        assertNull(drafts.takeReturned("alice"))
    }

    @Test fun `a deleted conversation keeps nothing unsent`() {
        val drafts = AttachmentDrafts()
        for (id in listOf("alice", "bob")) {
            drafts.setTypedText(id, "typed")
            drafts.returnText(id, "caption")
            drafts.put(id, attachmentDraftOf(listOf(Attachment(Uri.parse("content://a/1"), true))))
        }
        drafts.forget(org.robolectric.RuntimeEnvironment.getApplication(), "alice")
        assertEquals("", drafts.typedText("alice"))
        assertEquals(setOf("bob"), drafts.drafts.value.keys)
        assertEquals(setOf("bob"), drafts.returned.value.keys)
        assertEquals("typed", drafts.typedText("bob"))
    }

    @Test fun `a photo left out is deleted, and only photos still in a draft stay compressed`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val photo = java.io.File(app.cacheDir, "camera/photo_1.jpg").apply { parentFile!!.mkdirs(); writeText("x") }
        val taken = Attachment(Uri.parse("content://${app.packageName}.fileprovider/camera/photo_1.jpg"), true)
        val picked = Attachment(Uri.parse("content://a/1"), true)
        val drafts = AttachmentDrafts()
        drafts.put("alice", attachmentDraftOf(listOf(taken, picked)))
        drafts.keepCompressed(taken.uri, "T")
        drafts.keepCompressed(picked.uri, "P")
        assertEquals(mapOf(taken.uri to "T", picked.uri to "P"), drafts.compressedOf(listOf(taken, picked)))

        drafts.leaveOut(app, "alice", taken)
        assertEquals(false, photo.exists())
        assertEquals(listOf(picked), drafts.drafts.value.getValue("alice").attachments)
        assertEquals(mapOf(picked.uri to "P"), drafts.compressedOf(listOf(taken, picked)))

        drafts.remove("alice")
        drafts.keepCompressed(picked.uri, "late")
        assertTrue(drafts.compressedOf(listOf(picked)).isEmpty())
    }
}

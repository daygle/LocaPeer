package com.locapeer.messaging

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Something about to be sent: an attachment at [uri] with [text] as its caption, or only text. */
data class AttachmentDraft(val uri: Uri?, val isImage: Boolean, val text: String = "")

/**
 * Unsent text, attachments waiting for the user to confirm them, one per conversation, and content another app
 * shared that has no conversation yet. Held for the process, not by the screen: the app lock takes
 * the whole screen away when the user returns from the camera or a picker, and the draft must
 * still be there after unlocking.
 */
@Singleton
class AttachmentDrafts @Inject constructor() {
    private val _drafts = MutableStateFlow<Map<String, AttachmentDraft>>(emptyMap())
    val drafts: StateFlow<Map<String, AttachmentDraft>> = _drafts.asStateFlow()

    private var shared: AttachmentDraft? = null

    // Typed but unsent text, kept so that leaving the chat or turning the phone doesn't lose it.
    // In memory only: unsent words are never written to disk.
    private val typed = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun typedText(conversationId: String): String = typed[conversationId].orEmpty()

    fun setTypedText(conversationId: String, text: String) {
        if (text.isEmpty()) typed.remove(conversationId) else typed[conversationId] = text
    }

    fun put(conversationId: String, draft: AttachmentDraft) = _drafts.update { it + (conversationId to draft) }

    fun remove(conversationId: String) = _drafts.update { it - conversationId }

    /** Holds what another app shared until the user picks who gets it. */
    fun receiveShared(draft: AttachmentDraft) { shared = draft }

    /** Hands the shared content to the chosen conversation, where it is shown before sending. */
    fun assignShared(conversationId: String) {
        shared?.let { put(conversationId, it) }
        shared = null
    }

    fun discardShared() { shared = null }
}

/**
 * What an ACTION_SEND [intent] carries, or null when there is nothing usable. Any app can send
 * one, so only content links are followed, and never one to this app's own files: that would let
 * another app name a private file for the user to send.
 */
internal fun sharedDraftOf(intent: Intent, ownPackage: String): AttachmentDraft? {
    if (intent.action != Intent.ACTION_SEND) return null
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
    val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
    if (uri != null) {
        val authority = uri.authority.orEmpty().substringAfterLast('@')
        val foreign = authority.isNotEmpty() && authority != ownPackage && !authority.startsWith("$ownPackage.")
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || !foreign) return null
        val isImage = intent.type?.startsWith("image/") == true && intent.type != "image/svg+xml"
        return AttachmentDraft(uri, isImage, text)
    }
    return if (text.isBlank()) null else AttachmentDraft(null, false, text)
}

/** Photos taken from a chat. They live in the cache only until they are sent or dropped. */
internal object CameraCaptures {
    private const val STALE_AGE_MS = 24 * 60 * 60_000L

    private fun directory(context: Context) = File(context.cacheDir, "camera")

    /** A new empty place for the camera app to write a photo to. */
    fun create(context: Context): Uri {
        val directory = directory(context).apply { mkdirs() }
        val file = File(directory, "photo_${System.currentTimeMillis()}.jpg")
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    /** Deletes the photo behind [uri] if it is one of ours; a picked photo is left alone. */
    fun delete(context: Context, uri: Uri) {
        if (uri.authority != "${context.packageName}.fileprovider") return
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: return
        File(directory(context), name).delete()
    }

    /** Removes photos left behind when the app was closed before one was sent. */
    fun sweepStale(context: Context) {
        val cutoff = System.currentTimeMillis() - STALE_AGE_MS
        directory(context).listFiles { f -> f.lastModified() < cutoff }?.forEach { it.delete() }
    }
}

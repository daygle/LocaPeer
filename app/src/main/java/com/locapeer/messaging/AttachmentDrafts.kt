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
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class Attachment(val uri: Uri, val isImage: Boolean)

/** Something about to be sent: [attachments] with [text] as their caption, or only text. */
data class AttachmentDraft(
    val attachments: List<Attachment>,
    val text: String = "",
    /** More was shared than [MAX_SHARED_ATTACHMENTS]; the rest is not in [attachments]. */
    val isCut: Boolean = false
)

/** A draft of the first [MAX_SHARED_ATTACHMENTS] of [chosen], each once. */
internal fun attachmentDraftOf(chosen: List<Attachment>, text: String = ""): AttachmentDraft {
    val distinct = chosen.distinctBy { it.uri }
    return AttachmentDraft(distinct.take(MAX_SHARED_ATTACHMENTS), text, isCut = distinct.size > MAX_SHARED_ATTACHMENTS)
}

/** Most attachments taken from one share or one visit to a picker. Each travels as a message of its
 *  own, per recipient. The text of chat_share_limit names this number. */
internal const val MAX_SHARED_ATTACHMENTS = 10

/**
 * What is not sent yet: per conversation, the typed text and the attachments waiting for the user
 * to confirm them, and content another app shared that has no conversation yet. Held for the
 * process, not by the screen: the app lock takes the whole screen away when the user returns from
 * the camera or a picker, and the draft must still be there after unlocking.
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

    private val _returned = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Captions and notification replies that could not be sent, on their way back to the message box. Apart from [drafts]:
     *  the user may have picked new attachments meanwhile, and those must stay. */
    val returned: StateFlow<Map<String, String>> = _returned.asStateFlow()

    fun returnText(conversationId: String, text: String) =
        _returned.update { it + (conversationId to listOfNotNull(it[conversationId], text).joinToString("\n")) }

    fun takeReturned(conversationId: String): String? =
        _returned.getAndUpdate { it - conversationId }[conversationId]

    // Photos the preview has already compressed, so that sending doesn't do the same work again.
    // Only for photos in [drafts], which hold at most a few of 150 KB each.
    private val compressed = java.util.concurrent.ConcurrentHashMap<Uri, String>()

    fun keepCompressed(uri: Uri, base64: String) {
        compressed[uri] = base64
        // The draft may be gone by the time the photo is ready.
        dropUnusedCompressed()
    }

    /** What [keepCompressed] holds of [attachments]. Read it before removing their draft. */
    fun compressedOf(attachments: List<Attachment>): Map<Uri, String> =
        attachments.mapNotNull { a -> compressed[a.uri]?.let { a.uri to it } }.toMap()

    private fun dropUnusedCompressed() {
        val used = _drafts.value.values.flatMapTo(HashSet()) { draft -> draft.attachments.map { it.uri } }
        compressed.keys.retainAll(used)
    }

    /** Leaves [attachment] out of a conversation's draft and deletes the photo if it was taken for it. */
    fun leaveOut(context: Context, conversationId: String, attachment: Attachment) {
        _drafts.update { all ->
            val draft = all[conversationId] ?: return@update all
            all + (conversationId to draft.copy(attachments = draft.attachments - attachment))
        }
        dropUnusedCompressed()
        CameraCaptures.delete(context, attachment.uri)
    }

    /** Forgets everything unsent in a conversation that is being deleted. */
    fun forget(context: Context, conversationId: String) {
        typed.remove(conversationId)
        takeReturned(conversationId)
        _drafts.getAndUpdate { it - conversationId }[conversationId]
            ?.attachments?.forEach { CameraCaptures.delete(context, it.uri) }
        dropUnusedCompressed()
    }

    fun put(conversationId: String, draft: AttachmentDraft) {
        _drafts.update { it + (conversationId to draft) }
        dropUnusedCompressed()
    }

    fun remove(conversationId: String) {
        _drafts.update { it - conversationId }
        dropUnusedCompressed()
    }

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
 * What an ACTION_SEND or ACTION_SEND_MULTIPLE [intent] carries, or null when there is nothing
 * usable. Any app can send one, so only content links are followed, and never one to this app's
 * own files: that would let another app name a private file for the user to send. [typeOf] gives
 * the type of one item, for a share that mixes photos and files.
 */
internal fun sharedDraftOf(
    intent: Intent,
    ownPackage: String,
    typeOf: (Uri) -> String? = { null }
): AttachmentDraft? {
    val uris = when (intent.action) {
        Intent.ACTION_SEND ->
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                .orEmpty().filterNotNull()
        else -> return null
    }
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
    if (uris.isEmpty()) return if (text.isBlank()) null else AttachmentDraft(emptyList(), text)
    val usable = uris.filter { uri ->
        val authority = uri.authority.orEmpty().substringAfterLast('@')
        val foreign = authority.isNotEmpty() && authority != ownPackage && !authority.startsWith("$ownPackage.")
        uri.scheme == ContentResolver.SCHEME_CONTENT && foreign
    }
    if (usable.isEmpty()) return null
    // A share of several names one type for them all, and any share may name none in particular.
    val askEach = intent.action == Intent.ACTION_SEND_MULTIPLE || intent.type == null || intent.type == "*/*"
    // One more than is kept, to tell whether any were left out.
    val attachments = usable.distinct().take(MAX_SHARED_ATTACHMENTS + 1).map { uri ->
        val type = (if (askEach) typeOf(uri) else null) ?: intent.type
        Attachment(uri, isImage = type?.startsWith("image/") == true && type != "image/svg+xml")
    }
    return attachmentDraftOf(attachments, text)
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

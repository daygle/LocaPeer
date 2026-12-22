package com.locapeer.messaging

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Wire format for image / voice / file messages. Like [GroupWire], a media message is an ordinary
 * DM (kind ENCRYPTED_DM) whose content is this envelope, distinguished
 * from plain text by a leading [MAGIC] tag immediately followed by the JSON object. Plain text
 * messages stay raw, so older clients and the location-pin detection keep working untouched.
 *
 * The media bytes travel Base64-encoded inside [data] - aggressively downscaled/compressed and
 * size-capped before sending (see MediaUtils), so the payload stays within relay limits and the
 * zero-server E2E model is preserved (each recipient gets their own individually encrypted copy).
 * Files are NOT transcodable, so they are simply rejected above [MediaUtils.MAX_FILE_BYTES] rather
 * than downscaled - only genuinely small attachments (a contact card, a short note, a tiny PDF)
 * fit the per-recipient relay budget. Video is intentionally unsupported: any clip small enough to
 * inline would be unusably short/low-res, and the only alternative is out-of-band hosting, which
 * would break the zero-server model.
 */
@Serializable
data class MediaMessage(
    /** [MediaKind.IMAGE], [MediaKind.AUDIO], or [MediaKind.FILE]. */
    val kind: String,
    /** Base64 (NO_WRAP) of the media bytes: JPEG for images, AAC/m4a for audio, raw bytes for files. */
    val data: String,
    /** Audio only: recording length in milliseconds. */
    val durationMs: Long? = null,
    /** File only: original display name (e.g. "notes.pdf"), used for the bubble label and on open. */
    val filename: String? = null,
    /** File only: MIME type (e.g. "application/pdf"), used to launch the right viewer on open. */
    val mimeType: String? = null,
    /** Photo or file: words shown under it. Sent only to contacts whose release shows them (see
     *  [com.locapeer.nostr.CAPTION_PROTOCOL]); older ones ignore the unknown field. */
    val caption: String? = null
)

object MediaKind {
    const val IMAGE = "image"
    const val AUDIO = "audio"
    const val FILE = "file"
}

object MediaWire {
    /** Envelope tag: a leading U+0001 control character that a user cannot type, followed by
     *  "LPM1". The control character is the first guard; the `{`-follows check in [isEnvelope]
     *  and the JSON parse in [decode] are the second. */
    private const val MAGIC = "\u0001LPM1"

    /** Longest Base64 body accepted in a received envelope. The send side caps an image at
     *  150 KB and a file at 100 KB, so 400 KB of Base64 (~300 KB raw) leaves room without
     *  letting a hostile peer force a huge database row and a matching allocation. */
    private const val MAX_DATA_CHARS = 400_000

    /** Longest file name / MIME type accepted in a received envelope. */
    private const val MAX_LABEL_CHARS = 120

    /** Longest caption that travels inside the envelope. With the largest photo and a circle of
     *  [MAX_CAPTION_CIRCLE] others it still fits one event. */
    const val MAX_CAPTION_CHARS = 1000
    const val MAX_CAPTION_CIRCLE = 100

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(message: MediaMessage): String = MAGIC + json.encodeToString(MediaMessage.serializer(), bounded(message))

    // Older senders preserve the provider's full display name. Keep the attachment usable
    // and preserve short extensions when shortening the label for storage and display.
    private fun bounded(received: MediaMessage): MediaMessage {
        val message = received.copy(
            caption = received.caption?.take(MAX_CAPTION_CHARS)?.trimEnd { it.isHighSurrogate() }?.ifBlank { null }
        )
        val name = message.filename
        val mime = message.mimeType
        if ((name?.length ?: 0) <= MAX_LABEL_CHARS && (mime?.length ?: 0) <= MAX_LABEL_CHARS) return message
        val label = if (name != null && name.length > MAX_LABEL_CHARS) {
            val dot = name.lastIndexOf('.')
            val suffix = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
            name.take(MAX_LABEL_CHARS - suffix.length).trimEnd { it.isHighSurrogate() } + suffix
        } else name
        return message.copy(
            filename = label,
            mimeType = if (mime != null && mime.length > MAX_LABEL_CHARS) "application/octet-stream" else mime
        )
    }

    /** The one-line text standing in for a captioned attachment in lists, quotes and
     *  notifications, or null without a caption. */
    fun captionPreview(message: MediaMessage): String? = message.caption?.let {
        (if (message.kind == MediaKind.IMAGE) "📷 " else "📎 ") + it
    }

    /** Longest voice-note duration a bubble can render; anything longer is a bad envelope. */
    internal const val MAX_DURATION_MS = 60 * 60 * 1000L

    /** True when [plaintext] looks like a media envelope - the [MAGIC] tag immediately followed by
     *  the opening `{` of the JSON body - even if the body itself fails to decode. Lets callers
     *  avoid rendering a raw (possibly corrupted) envelope as message text, without misfiring on a
     *  plain message a user simply typed starting with "LPM1". */
    fun isEnvelope(plaintext: String): Boolean =
        plaintext.startsWith(MAGIC) && plaintext.getOrNull(MAGIC.length) == '{'

    /** True when a received [message] stays within the bounds the send side enforces. Received
     *  envelopes are untrusted, so the same caps are re-checked on the way in. */
    internal fun isValid(message: MediaMessage): Boolean {
        if (message.kind != MediaKind.IMAGE &&
            message.kind != MediaKind.AUDIO &&
            message.kind != MediaKind.FILE
        ) return false
        if (message.data.isEmpty() || message.data.length > MAX_DATA_CHARS) return false
        if ((message.filename?.length ?: 0) > MAX_LABEL_CHARS) return false
        if ((message.mimeType?.length ?: 0) > MAX_LABEL_CHARS) return false
        // Bounded above too: an absurd peer-supplied length overflows the seconds label.
        if ((message.durationMs ?: 0L) !in 0L..MAX_DURATION_MS) return false
        return true
    }

    /** Returns the decoded media message, or null when [plaintext] is not a media envelope or
     *  the body is outside [isValid]'s bounds. */
    fun decode(plaintext: String): MediaMessage? {
        if (!plaintext.startsWith(MAGIC)) return null
        val message = try {
            json.decodeFromString(MediaMessage.serializer(), plaintext.substring(MAGIC.length))
        } catch (e: Exception) {
            return null
        }
        return bounded(message).takeIf { isValid(it) }
    }
}

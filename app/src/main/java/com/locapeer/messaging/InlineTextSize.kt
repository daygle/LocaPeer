package com.locapeer.messaging

import kotlinx.serialization.json.JsonPrimitive

internal enum class TextSendResult { Sent, TooLarge, Failed }

// The text is the plain content of the rumor, which a gift wrap encrypts twice (the seal, then
// the wrap), each time Base64-encoded after NIP-44 pads it to its next bucket. A rumor of up to
// 224 KiB pads to 224 KiB and the seal around it to 320 KiB, which still fits the relay's
// 512 KiB event limit after Base64; one byte more pads the seal to 384 KiB and the wrap goes
// over. This leaves room for the rumor's other fields under that 224 KiB.
private const val MAX_INLINE_CONTENT_UTF8_BYTES = 216 * 1024

/** Whether [plaintext] fits one event, measured as it is written into the event's JSON. */
internal fun fitsInlineTextMessage(plaintext: String): Boolean {
    // Quick reject: JSON escaping never makes a string shorter.
    if (plaintext.length > MAX_INLINE_CONTENT_UTF8_BYTES) return false
    return JsonPrimitive(plaintext).toString().encodeToByteArray().size <= MAX_INLINE_CONTENT_UTF8_BYTES
}

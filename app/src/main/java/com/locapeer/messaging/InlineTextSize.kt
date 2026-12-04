package com.locapeer.messaging

internal enum class TextSendResult { Sent, TooLarge, Failed }

// Above 320 KiB, NIP-44 pads to at least 384 KiB. The header, nonce and MAC
// push that bucket past the relay's 512 KiB limit after Base64 encoding, even
// before the event fields and recipient tag are added.
private const val MAX_INLINE_TEXT_UTF8_BYTES = 320 * 1024

internal fun fitsInlineTextMessage(plaintext: String): Boolean =
    plaintext.length <= MAX_INLINE_TEXT_UTF8_BYTES &&
        plaintext.encodeToByteArray().size <= MAX_INLINE_TEXT_UTF8_BYTES

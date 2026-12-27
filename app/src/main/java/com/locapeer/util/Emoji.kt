package com.locapeer.util

private const val JOINER = '\u200D'
private const val EMOJI_STYLE = '\uFE0F'
private const val KEYCAP = '\u20E3'
private val REGIONAL_LETTERS = 0x1F1E6..0x1F1FF
private val SKIN_TONES = 0x1F3FB..0x1F3FF
private val FLAG_TAGS = 0xE0020..0xE007F
private val PICTURES = 0x1F000..0x1FAFF
private val OLDER_SYMBOLS = 0x2000..0x32FF

/** Emoji among the older characters that do not count as [OLDER_SYMBOLS]: © ® ‼ ⁉ ℹ ↔ ⤴ ⤵ ◻ ◼ ◽ ◾ 〰 〽. */
private val OTHER_EMOJI = setOf(
    0xA9, 0xAE, 0x203C, 0x2049, 0x2139, 0x2194, 0x2934, 0x2935, 0x25FB, 0x25FC, 0x25FD, 0x25FE, 0x3030, 0x303D
)

/** Longer than any real emoji. A family with a skin tone each is about half of this. */
private const val MAX_EMOJI_CHARS = 40

/**
 * Where the emoji that starts at [start] of [text] ends, or [start] if there is none. One emoji
 * can be many characters: a flag, a skin tone, a family. Done here because Android's own rules
 * differ by version, and split the newer ones.
 */
internal fun emojiEnd(text: String, start: Int): Int {
    var end = singleEmojiEnd(text, start)
    while (end > start && text.getOrNull(end) == JOINER) {
        val next = singleEmojiEnd(text, end + 1)
        if (next == end + 1) break
        end = next
    }
    return end
}

private fun singleEmojiEnd(text: String, start: Int): Int {
    if (start >= text.length) return start
    val code = text.codePointAt(start)
    var end = start + Character.charCount(code)
    if (code in REGIONAL_LETTERS) {
        // Two of these are a flag; one alone is a letter in a box.
        val paired = end < text.length && text.codePointAt(end) in REGIONAL_LETTERS
        return if (paired) end + 2 else start
    }
    if (code < 0x80) {
        if (text.getOrNull(end) == EMOJI_STYLE) end++
        return if ((code.toChar() in '0'..'9' || code == '#'.code || code == '*'.code) && text.getOrNull(end) == KEYCAP) end + 1 else start
    }
    val isEmoji = code in OTHER_EMOJI || (code in PICTURES && code !in SKIN_TONES) ||
        (code in OLDER_SYMBOLS && Character.getType(code) == Character.OTHER_SYMBOL.toInt())
    if (!isEmoji) return start
    while (end < text.length) {
        val next = text.codePointAt(end)
        if (next != EMOJI_STYLE.code && next !in SKIN_TONES && next !in FLAG_TAGS) break
        end += Character.charCount(next)
    }
    return end
}

/** [value] if it is exactly one emoji, else empty. Used on what a contact or a backup file sends. */
internal fun normalizeEmoji(value: String): String =
    value.takeIf { it.length in 1..MAX_EMOJI_CHARS && emojiEnd(it, 0) == it.length }.orEmpty()

/** The last emoji in [text], or null: what someone meant who typed a new one after the old. */
internal fun lastEmoji(text: String): String? {
    var last: String? = null
    var at = 0
    while (at < text.length) {
        val end = emojiEnd(text, at)
        if (end > at) {
            normalizeEmoji(text.substring(at, end)).ifEmpty { null }?.let { last = it }
            at = end
        } else {
            at += Character.charCount(text.codePointAt(at))
        }
    }
    return last
}

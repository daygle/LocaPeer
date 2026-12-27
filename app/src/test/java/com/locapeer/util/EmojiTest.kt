package com.locapeer.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiTest {
    private val whole = listOf("🐶", "❤️", "✈️", "⚽", "👍🏽", "🇦🇺", "👨‍👩‍👧‍👦", "🏳️‍🌈", "🏴󠁧󠁢󠁥󠁮󠁧󠁿", "1️⃣", "🥷")

    @Test
    fun `one emoji is kept, however many characters it takes`() {
        whole.forEach { assertEquals(it, normalizeEmoji(it)) }
    }

    @Test
    fun `every emoji Java knows is recognised`() {
        val missed = (0x80..0x1FFFF).filter { Character.isEmoji(it) && !Character.isEmojiModifier(it) && it !in 0x1F1E6..0x1F1FF }
            .also { assertTrue(it.size > 1000) }
            .map { String(Character.toChars(it)) + if (Character.isEmojiPresentation(it)) "" else "\uFE0F" }
            .filter { normalizeEmoji(it) != it }
        assertEquals(emptyList<String>(), missed)
    }

    @Test
    fun `anything else a contact or a file sends is dropped`() {
        val others = listOf("", " ", "A", "7", "#", "ab", "🐶🐱", "🐶 ", "🐶a", "\u200D", "\uFE0F", "🏽", "🇦", "\uD83D", "陈", "🐶\u200D", "🐶" + "\uFE0F".repeat(60))
        others.forEach { assertEquals(it, "", normalizeEmoji(it)) }
    }

    @Test
    fun `the last emoji typed counts`() {
        assertEquals("🐱", lastEmoji("🐶🐱"))
        whole.forEach { assertEquals(it, lastEmoji("🐶 hi $it!")) }
        assertNull(lastEmoji("no 7 #"))
        assertNull(lastEmoji(""))
    }
}

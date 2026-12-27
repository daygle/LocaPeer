package com.locapeer.util

import org.junit.Assert.assertEquals
import org.junit.Test

class NameInitialTest {
    @Test
    fun `a name is shown by its first letter, or a whole emoji`() {
        val names = mapOf(
            "maya" to "M", "Élise" to "É", " sam" to "S", "陈" to "陈", "7up" to "7",
            "🐶 Rex" to "🐶", "👨‍👩‍👧 Home" to "👨‍👩‍👧", "🇦🇺Al" to "🇦🇺", "" to "?", "  " to "?"
        )
        names.forEach { (name, initial) -> assertEquals(name, initial, nameInitial(name)) }
    }
}

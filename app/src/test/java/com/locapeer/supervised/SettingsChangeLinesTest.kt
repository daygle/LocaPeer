package com.locapeer.supervised

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsChangeLinesTest {

    @Test
    fun `a first summary is shown as it arrived`() {
        assertEquals(listOf("a", "b"), mergeSettingsChangeLines(null, listOf("a", "b")))
    }

    @Test
    fun `a later summary keeps the lines already shown, newest last`() {
        assertEquals(
            listOf("a", "b", "c"),
            mergeSettingsChangeLines(listOf("a", "b"), listOf("c"))
        )
    }

    @Test
    fun `only the newest lines are kept`() {
        assertEquals(
            listOf("c", "d", "e"),
            mergeSettingsChangeLines(listOf("a", "b"), listOf("c", "d", "e"), maxLines = 3)
        )
    }
}

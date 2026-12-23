package com.locapeer.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Google Play refuses texts over its limits, so they are checked here before anyone pastes them. */
class PlayStoreTextTest {
    private val languages = File("../play-store").listFiles { file -> file.isDirectory }.orEmpty().toList()

    private fun File.length(name: String) = resolve(name).readText().trim().length

    @Test fun `the listing fits Google Play's limits`() {
        assertTrue(languages.isNotEmpty())
        languages.forEach { language ->
            assertTrue("$language title", language.length("title.txt") in 1..30)
            assertTrue("$language short description", language.length("short-description.txt") in 1..80)
            assertTrue("$language full description", language.length("full-description.txt") in 1..4000)
            language.resolve("release-notes").listFiles().orEmpty().forEach {
                assertTrue("$it", it.readText().trim().length in 1..500)
            }
        }
    }

    @Test fun `the texts use normal dashes`() {
        val withLongDash = languages.flatMap { it.walk() }
            .filter { it.extension == "txt" && it.readText().contains(Regex("[\u2012-\u2015]")) }
        assertEquals(emptyList<File>(), withLongDash)
    }
}

package com.locapeer.supervised

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsChangeLinesTest {
    private val changes = (1..64).map { "Change $it" }

    @Test
    fun `two full summaries keep every line in order without an indicator`() {
        val first = mergeSettingsChangeLines(null, changes.take(8), 0L)
        assertEquals(changes.take(8), first.lines)
        val second = mergeSettingsChangeLines(first, changes.subList(8, 16), 100L)
        assertEquals(changes.take(16).joinToString("\n"), second.notificationText(Locale.US))
    }

    @Test
    fun `the counter accumulates across batches without taking a line from the latest sixteen`() {
        var summary = mergeSettingsChangeLines(null, changes.take(16), 0L)
        summary = mergeSettingsChangeLines(summary, changes.subList(16, 20), 100L)
        assertEquals("+4 …\n" + changes.subList(4, 20).joinToString("\n"), summary.notificationText(Locale.US))
        for (batch in changes.drop(20).chunked(8)) {
            summary = mergeSettingsChangeLines(summary, batch, 200L)
        }
        assertEquals(48, summary.omitted)
        assertEquals(changes.takeLast(16), summary.lines)
    }

    @Test
    fun `a new window clears both previous lines and the omission count`() {
        val previous = mergeSettingsChangeLines(null, List(20) { "same" }, 0L)
        assertEquals(4, previous.omitted)
        val next = mergeSettingsChangeLines(previous, listOf("fresh"), 600_001L)
        assertEquals("fresh", next.notificationText(Locale.US))
        assertEquals(0, next.omitted)
    }
}

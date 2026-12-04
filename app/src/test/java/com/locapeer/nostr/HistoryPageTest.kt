package com.locapeer.nostr

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryPageTest {
    @Test
    fun matchesTheRelayWireFormat() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        val id = "a".repeat(64)
        val cursor = HistoryCursor(42, id)
        assertEquals("{}", json.encodeToString(HistoryPage.serializer(), HistoryPage()))
        assertEquals(HistoryPage(cursor), json.decodeFromString<HistoryPage>(
            """{"before":{"created_at":42,"id":"$id"}}"""
        ))
    }

    @Test
    fun continuesAcrossTimestampTiesWithoutRepeatingTheCursor() {
        val before = HistoryCursor(42, "b".repeat(64))
        assertTrue(HistoryCursor(42, "a".repeat(64)).isBefore(before))
        assertTrue(HistoryCursor(41, "c".repeat(64)).isBefore(before))
        assertFalse(before.isBefore(before))
        assertFalse(HistoryCursor(42, "c".repeat(64)).isBefore(before))
    }
}

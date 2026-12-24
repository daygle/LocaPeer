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

    @Test
    fun legacyPagingStepsBackWithUntilAndStops() {
        val first = NostrFilter(kinds = listOf(1059), since = 100, limit = 1000, historyPage = HistoryPage())
        val second = legacyNextPage(first, oldestCreatedAt = 500)
        assertEquals(first.copy(until = 500), second)
        assertEquals(first.copy(until = 400), legacyNextPage(second!!, oldestCreatedAt = 400))
        // No progress (a full page all in one second), nothing delivered, or past the start.
        assertEquals(null, legacyNextPage(second, oldestCreatedAt = 500))
        assertEquals(null, legacyNextPage(first, oldestCreatedAt = Long.MAX_VALUE))
        assertEquals(null, legacyNextPage(first, oldestCreatedAt = 99))
    }

    @Test
    fun untilIsLeftOutOfTheWireFormatUntilSet() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        assertEquals("""{"since":1}""", json.encodeToString(NostrFilter.serializer(), NostrFilter(since = 1)))
        assertEquals("""{"since":1,"until":2}""", json.encodeToString(NostrFilter.serializer(), NostrFilter(since = 1, until = 2)))
    }

    @Test
    fun liveSubscriptionResumesFromWhereTheRelayLeftOff() {
        val live = NostrFilter(kinds = listOf(1059, 21059), pTags = listOf("a".repeat(64)), since = 1_000)
        val resumeAt = 1_000_000L
        assertEquals(
            live.copy(since = resumeAt - GIFT_WRAP_MAX_BACKDATE_S - LIVE_RESUME_MARGIN_S),
            resumedLiveFilter(live, resumeAt)
        )
        // Never earlier than the subscription's own start, and unchanged without a resume point.
        assertEquals(live, resumedLiveFilter(live, 2_000L))
        assertEquals(live, resumedLiveFilter(live, null))
        assertEquals(NostrFilter(kinds = listOf(1)), resumedLiveFilter(NostrFilter(kinds = listOf(1)), resumeAt))
    }

    @Test
    fun aCursorThatLeadsNowhereFallsBackToTheDate() {
        val good = HistoryCursor(500, "a".repeat(64))
        val first = NostrFilter(kinds = listOf(1059), since = 100, limit = 1000, historyPage = HistoryPage())
        val second = first.copy(historyPage = HistoryPage(good))
        assertEquals(second, cursorNextPage(first, good, oldestCreatedAt = 500))
        // Repeated, malformed or before the start: on from the oldest event, without a cursor.
        assertEquals(first.copy(until = 450), cursorNextPage(second, good, oldestCreatedAt = 450))
        assertEquals(first.copy(until = 450), cursorNextPage(second, null, oldestCreatedAt = 450))
        assertEquals(first.copy(until = 450), cursorNextPage(first, HistoryCursor(400, "nonsense"), oldestCreatedAt = 450))
        assertEquals(first.copy(until = 450), cursorNextPage(first, HistoryCursor(99, "a".repeat(64)), oldestCreatedAt = 450))
        assertEquals(first.copy(until = 425), cursorNextPage(first.copy(until = 450), good, oldestCreatedAt = 425))
        // No further back by date either: stop, so a relay that repeats itself can't loop.
        assertEquals(null, cursorNextPage(second.copy(until = 450), good, oldestCreatedAt = 450))
        assertEquals(null, cursorNextPage(second, good, oldestCreatedAt = Long.MAX_VALUE))
        assertEquals(null, cursorNextPage(second, null, oldestCreatedAt = Long.MAX_VALUE))
    }
}

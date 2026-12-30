package com.locapeer.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxAckTrackerTest {
    @Test fun `flush can retry an expired row without scheduling it for deletion`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 30_000)
        tracker.sent("expired", "a", 1L, 0L)
        tracker.sent("recent", "b", 2L, 1L)
        tracker.sent("live", "c", null, 0L)
        tracker.answered(sentAtMs = 2L)
        tracker.releaseTimedOutRows(30_000)
        assertFalse(tracker.isRowInFlight(1L))
        assertTrue(tracker.isRowInFlight(2L))
        assertEquals(listOf("live"), tracker.expire(30_000).map { it.eventId })
        tracker.sent("expired", "a", 1L, 30_000)
        assertEquals(1L, tracker.acknowledged("expired")?.pendingRowId)
    }

    @Test fun `an unanswered row is sent again a few times per connection`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 1_000)
        var now = 0L
        /** Whether a row sent now, and never answered, is to be sent again. */
        fun retried(): Boolean {
            tracker.sent("e$now", "m", pendingRowId = 1, nowMs = now, bytes = 0)
            assertFalse("not timed out yet", tracker.takeUnansweredRows(now + 999))
            now += 1_000
            return tracker.takeUnansweredRows(now).also {
                assertFalse("reported once", tracker.takeUnansweredRows(now))
            }
        }
        repeat(MAX_UNANSWERED_RETRIES) { assertTrue(retried()) }
        assertFalse(retried())
        assertTrue("no flush takes it along", tracker.holdsRow(1))
        tracker.resetRetries()
        assertFalse(tracker.holdsRow(1))
        repeat(MAX_UNANSWERED_RETRIES) { assertTrue(retried()) }
        assertFalse(retried())
        tracker.drainOnClose()
        assertFalse(tracker.holdsRow(1))
        assertTrue("a new connection tries again", retried())
    }

    @Test fun `the in-flight count bounds a paced flush`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 30_000)
        tracker.sent("e1", "msg1", pendingRowId = 1, nowMs = 0)
        tracker.sent("e2", "msg2", pendingRowId = null, nowMs = 0)
        assertEquals(2, tracker.inFlightCount())
        tracker.acknowledged("e1")
        assertEquals(1, tracker.inFlightCount())
        tracker.answered(sentAtMs = 1)
        tracker.expire(30_000)
        assertEquals(0, tracker.inFlightCount())
    }

    @Test fun `an OK resolves exactly the event it names`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 30_000)
        tracker.sent("e1", "msg1", pendingRowId = 7, nowMs = 0)
        tracker.sent("e2", "msg2", pendingRowId = null, nowMs = 0)
        assertEquals(7L, tracker.acknowledged("e1")?.pendingRowId)
        assertNull("already resolved", tracker.acknowledged("e1"))
        assertEquals(listOf("e2"), tracker.drainOnClose().map { it.eventId })
    }

    @Test fun `a close hands back every unanswered event once`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 30_000)
        tracker.sent("live", "m", pendingRowId = null, nowMs = 0)
        tracker.sent("row", "m", pendingRowId = 3, nowMs = 0)
        assertTrue(tracker.isRowInFlight(3))
        assertEquals(setOf("live", "row"), tracker.drainOnClose().map { it.eventId }.toSet())
        assertTrue(tracker.drainOnClose().isEmpty())
        assertFalse(tracker.isRowInFlight(3))
    }

    @Test fun `live sends swallowed by a dead connection are handed back however long it took`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 1_000)
        tracker.sent("arrived", "m", pendingRowId = null, nowMs = 0)
        tracker.answered(sentAtMs = 10)
        tracker.sent("lost", "m", pendingRowId = null, nowMs = 20)
        assertEquals(listOf("arrived"), tracker.expire(nowMs = 200_000).map { it.eventId })
        assertEquals(listOf("lost"), tracker.drainOnClose().map { it.eventId })
    }

    @Test fun `live sends a relay never answers expire instead of piling up`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 1_000)
        tracker.sent("old", "m", pendingRowId = null, nowMs = 0)
        tracker.sent("new", "m", pendingRowId = null, nowMs = 900)
        tracker.answered(sentAtMs = 950)
        assertEquals(listOf("old"), tracker.expire(nowMs = 1_000).map { it.eventId })
        assertEquals(listOf("new"), tracker.drainOnClose().map { it.eventId })
    }

    @Test fun `a later answer never marks an unanswered durable row as delivered`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 1_000)
        tracker.sent("durable", "m", pendingRowId = 1, nowMs = 0)
        tracker.answered(sentAtMs = 10)
        assertEquals(emptyList<String>(), tracker.expire(nowMs = 200_000).map { it.eventId })
        assertTrue("kept tracked until its reservation is released for retry", tracker.isRowInFlight(1))
        tracker.releaseTimedOutRows(nowMs = 200_000)
        assertFalse(tracker.isRowInFlight(1))
        tracker.sent("durable", "m", pendingRowId = 1, nowMs = 200_000)
        assertEquals(1L, tracker.acknowledged("durable")?.pendingRowId)
    }

    @Test fun `only final NIP-01 rejections stop retries`() {
        for (m in listOf("duplicate: have it", "invalid: bad sig", "blocked: no", "pow: 20 bits", "restricted: auth")) {
            assertTrue(m, OutboxAckTracker.isFinalRejection(m))
        }
        for (m in listOf("rate-limited: slow down", "error: db down", "", "no prefix here")) {
            assertFalse(m, OutboxAckTracker.isFinalRejection(m))
        }
    }

    @Test fun `an event is awaited until its relay answers`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 1_000)
        tracker.sent("wrap", "m", pendingRowId = null, nowMs = 0, innerId = "event")
        assertTrue(tracker.isAwaiting("event"))
        tracker.acknowledged("wrap")
        assertFalse(tracker.isAwaiting("event"))
    }

    @Test fun `unanswered events are given time to leave on a slow link`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 1_000)
        assertEquals(0L, tracker.sendTimeMs())
        tracker.sent("photo", "m", pendingRowId = 1, nowMs = 0, bytes = 400 * 1024)
        tracker.sent("text", "m", pendingRowId = 2, nowMs = 0, bytes = 2 * 1024)
        assertEquals(201_000L, tracker.sendTimeMs())
        tracker.acknowledged("photo")
        assertEquals(1_000L, tracker.sendTimeMs())
        tracker.sent("video", "m", pendingRowId = 3, nowMs = 0, bytes = 100 * 1024 * 1024)
        assertEquals("the wait has a limit", 600_000L, tracker.sendTimeMs())
    }

    @Test fun `an event times out only once it and those before it had time to leave`() {
        val tracker = OutboxAckTracker(ackTimeoutMs = 30_000)
        tracker.sent("first", "m", pendingRowId = 1, nowMs = 0, bytes = 200 * 1024) // leaves by 100 s
        tracker.sent("second", "m", pendingRowId = 2, nowMs = 0, bytes = 200 * 1024) // by 200 s
        tracker.releaseTimedOutRows(129_999)
        assertTrue(tracker.isRowInFlight(1))
        tracker.releaseTimedOutRows(130_000)
        assertFalse(tracker.isRowInFlight(1))
        tracker.releaseTimedOutRows(229_999)
        assertTrue("it waited behind the first", tracker.isRowInFlight(2))
        tracker.releaseTimedOutRows(230_000)
        assertFalse(tracker.isRowInFlight(2))
    }

    @Test fun `a duplicate answer counts as sent`() {
        assertTrue(OutboxAckTracker.isDuplicate("duplicate: have it"))
        assertFalse(OutboxAckTracker.isDuplicate("blocked: duplicate"))
    }
}

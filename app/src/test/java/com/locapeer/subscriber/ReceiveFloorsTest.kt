package com.locapeer.subscriber

import com.locapeer.nostr.NostrEventKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiveFloorsTest {
    private val floors = ReceiveFloors(control = 10L, messages = 20L, heartbeats = 30L, liveOnly = 40L)

    @Test fun `each kind keeps the window its own subscription used to have`() {
        assertEquals(30L, floors.floorFor(NostrEventKind.HEARTBEAT))
        assertEquals(30L, floors.floorFor(NostrEventKind.SOS_ALERT))
        assertEquals(20L, floors.floorFor(NostrEventKind.ENCRYPTED_DM))
        assertEquals(20L, floors.floorFor(NostrEventKind.READ_RECEIPT))
        assertEquals(10L, floors.floorFor(NostrEventKind.PEER_REMOVED))
        assertEquals(10L, floors.floorFor(NostrEventKind.CIRCLE_LEAVE))
        assertEquals(10L, floors.floorFor(NostrEventKind.ARRIVAL))
        assertEquals(10L, floors.floorFor(NostrEventKind.SOS_ENDED))
        assertEquals(10L, floors.floorFor(NostrEventKind.EVENT_DELETION))
    }

    @Test fun `a live-view request has a window of its own`() {
        assertEquals(40L, floors.floorFor(NostrEventKind.LIVE_VIEW_REQUEST))
    }

    private val now = 1_800_000_000L
    private val day = 24 * 3600L

    @Test fun `a session starts just before the saved sync points`() {
        assertEquals(
            ReceiveFloors(control = now - 65, messages = now - 370, heartbeats = now - 85, liveOnly = now - 3600),
            receiveFloorsAt(now, lastControl = now - 60, lastMessage = now - 70, lastHeartbeat = now - 80)
        )
    }

    @Test fun `each window has its own limit`() {
        val floors = receiveFloorsAt(now, lastControl = 0L, lastMessage = now - 90 * day, lastHeartbeat = 0L)
        assertEquals(now - 30 * day, floors.control)
        assertEquals(now - 30 * day, floors.messages)
        assertEquals(now - 7 * day, floors.heartbeats)
    }

    @Test fun `sync points ahead of the clock do not hold back new events`() {
        val floors = receiveFloorsAt(now, now + day, now + day, now + day)
        listOf(NostrEventKind.HEARTBEAT, NostrEventKind.PEER_REMOVED, NostrEventKind.ENCRYPTED_DM).forEach {
            assertTrue("kind $it", floors.floorFor(it) <= now)
        }
    }

    @Test fun `a viewer whose clock is behind can still ask for a live view`() {
        val floors = receiveFloorsAt(now, now, now, now)
        assertTrue(now - 10 * 60 >= floors.floorFor(NostrEventKind.LIVE_VIEW_REQUEST))
    }

    @Test fun `an old event is taken only when it was sent after the last session`() {
        val floor = now
        val written = now - 3 * 3600L
        // Written offline and sent ten minutes after this session started, with the wrap up to an hour back.
        assertTrue(arrivedLate(written, wrappedAt = now + 600, floor))
        assertTrue(arrivedLate(written, wrappedAt = now + 600 - 3600, floor))
        // Sent at once: a relay repeats what an earlier session had.
        assertFalse(arrivedLate(written, wrappedAt = written - 1800, floor))
        // Held back as well, but sent long before this session.
        assertFalse(arrivedLate(written, wrappedAt = now - 3601, floor))
        // Not older than the floor, so there is nothing to decide.
        assertFalse(arrivedLate(now + 5, wrappedAt = now + 6, floor))
    }

    @Test fun `nothing is held back before the subscriptions exist`() {
        val none: ReceiveFloors? = null
        assertEquals(0L, none.floorFor(NostrEventKind.HEARTBEAT))
    }
}

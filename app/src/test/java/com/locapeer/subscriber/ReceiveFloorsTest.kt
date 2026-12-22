package com.locapeer.subscriber

import com.locapeer.nostr.NostrEventKind
import org.junit.Assert.assertEquals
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
        assertEquals(10L, floors.floorFor(NostrEventKind.EVENT_DELETION))
    }

    @Test fun `a live-view request only counts from the session start`() {
        assertEquals(40L, floors.floorFor(NostrEventKind.LIVE_VIEW_REQUEST))
    }

    @Test fun `nothing is held back before the subscriptions exist`() {
        val none: ReceiveFloors? = null
        assertEquals(0L, none.floorFor(NostrEventKind.HEARTBEAT))
    }
}

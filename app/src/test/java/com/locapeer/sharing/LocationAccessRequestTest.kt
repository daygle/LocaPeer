package com.locapeer.sharing

import com.locapeer.data.entity.PeerEntity
import com.locapeer.subscriber.roleAfterTrackAccept
import org.junit.Assert.assertEquals
import org.junit.Test

class LocationAccessRequestTest {
    @Test
    fun `asking to see a contact suggests that they send, and keeps what we already send`() {
        assertEquals(PeerEntity.ROLE_SEND, locationAccessRequestRole(PeerEntity.ROLE_NONE))
        assertEquals(PeerEntity.ROLE_SEND, locationAccessRequestRole(PeerEntity.ROLE_RECEIVE))
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, locationAccessRequestRole(PeerEntity.ROLE_SEND))
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, locationAccessRequestRole(PeerEntity.ROLE_SEND_RECEIVE))
    }

    @Test
    fun `accepting the suggestion lets us see them without changing what we send`() {
        fun afterAccept(ourRole: String) = roleAfterTrackAccept(ourRole, locationAccessRequestRole(ourRole))
        assertEquals(PeerEntity.ROLE_RECEIVE, afterAccept(PeerEntity.ROLE_NONE))
        assertEquals(PeerEntity.ROLE_RECEIVE, afterAccept(PeerEntity.ROLE_RECEIVE))
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, afterAccept(PeerEntity.ROLE_SEND))
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, afterAccept(PeerEntity.ROLE_SEND_RECEIVE))
    }
}

package com.locapeer.map

import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which contacts are on the map. */
class MapPinTest {
    private val now = 1_000_000_000L
    private val hour = 60 * 60_000L

    private fun shown(role: String, isSos: Boolean? = null, receivedAgo: Long = 0) = hasMapPin(
        PeerEntity(deviceId = "a", displayName = "", publicKeyHex = "a", relayUrl = "", locationRole = role),
        isSos?.let {
            HeartbeatEntity(
                deviceId = "a", displayName = "", timestamp = 0, receivedAt = now - receivedAgo, lat = 1.0, lng = 1.0,
                accuracy = 5f, battery = 50, motionState = "WALKING", expectedIntervalSeconds = 15, isSos = it
            )
        },
        now
    )

    @Test fun `a contact whose location we receive is, with or without a position`() {
        assertEquals(true, shown(PeerEntity.ROLE_RECEIVE))
        assertEquals(true, shown(PeerEntity.ROLE_SEND_RECEIVE, isSos = false, receivedAgo = 100 * hour))
    }

    @Test fun `another contact is only for a day after an SOS`() {
        assertEquals(false, shown(PeerEntity.ROLE_SEND))
        assertEquals(false, shown(PeerEntity.ROLE_SEND, isSos = false))
        assertEquals(true, shown(PeerEntity.ROLE_SEND, isSos = true, receivedAgo = hour))
        assertEquals(true, shown("NONE", isSos = true))
        assertEquals(false, shown("NONE", isSos = true, receivedAgo = 25 * hour))
    }
}

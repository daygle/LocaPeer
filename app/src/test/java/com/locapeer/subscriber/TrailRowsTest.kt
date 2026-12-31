package com.locapeer.subscriber

import com.locapeer.beacon.HeartbeatPayload
import com.locapeer.beacon.TrailPoint
import com.locapeer.beacon.trailPoint
import com.locapeer.data.entity.HeartbeatEntity
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** What is taken from the trail of a contact's heartbeat. */
class TrailRowsTest {
    private val sentAt = 1_800_000_000_000L
    private val heartbeat = HeartbeatEntity(
        deviceId = "ann", displayName = "Ann", timestamp = sentAt, lat = 1.0, lng = 1.0, accuracy = 5f, battery = 80,
        motionState = "STATIONARY", receivedAt = sentAt + 500, expectedIntervalSeconds = 60, pinColor = "#1976D2",
        altitude = 30.0
    )

    private fun payload(positionAge: Long = 0, vararg trail: TrailPoint) = HeartbeatPayload(
        deviceId = "ann", displayName = "Ann", timestamp = "", lat = 1.0, lng = 1.0, accuracy = 5f, battery = 80,
        motionState = "STATIONARY", expectedIntervalSeconds = 60, positionAgeSeconds = positionAge, trail = trail.toList()
    )

    private fun point(age: Long, lat: Double = 1.0, lng: Double = 1.0) = TrailPoint(age, lat, lng, 5f)

    @Test fun `a position keeps its place, time and motion through the wire`() {
        val passed = heartbeat.copy(
            timestamp = sentAt - 30_400, lat = 1.234567, lng = 2.345678, accuracy = 7.4f, speed = 13.44f,
            bearing = 90.2f, motionState = "DRIVING"
        )
        val received = Json.decodeFromString<HeartbeatPayload>(
            Json.encodeToString(payload(0, trailPoint(passed, sentAt, "STATIONARY")))
        )
        assertEquals(
            heartbeat.copy(
                timestamp = sentAt - 30_000, capturedAt = sentAt - 30_000, lat = 1.23457, lng = 2.34568, accuracy = 7f,
                speed = 13.4f, bearing = 90f, motionState = "DRIVING", altitude = 0.0
            ),
            trailRows(received, heartbeat).single()
        )
    }

    @Test fun `without a trail the payload is the same as before`() =
        assertFalse(Json.encodeToString(payload()).contains("trail"))

    @Test fun `nothing newer than the heartbeat's own position or absurdly old is taken`() {
        val rows = trailRows(
            payload(20, point(-60), point(0), point(10), point(20), point(40), point(Long.MAX_VALUE)), heartbeat
        )
        assertEquals(listOf(sentAt - 20_000, sentAt - 40_000), rows.map { it.timestamp })
    }

    @Test fun `what can't be a position is left out, and there is a limit`() {
        assertEquals(0, trailRows(payload(0, point(10, lat = 91.0), point(20, lng = -181.0)), heartbeat).size)
        val many = Array(500) { point(it + 1L) }
        assertEquals(100, trailRows(payload(0, *many), heartbeat).size)
    }
}

package com.locapeer.subscriber

import android.app.Application
import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.beacon.HeartbeatPayload
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.proximity.ProximityEngine
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

/** A heartbeat sent just now can still carry an old position, which must not raise an area alert. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class StalePositionAlertTest {
    private val alex = "a".repeat(64)
    private val sentAt = System.currentTimeMillis()

    /** The readings the geofence engine was asked to judge. */
    private fun evaluated(positionAgeSeconds: Long, latest: HeartbeatEntity? = null, pinEmoji: String = ""): List<HeartbeatEntity> = runBlocking {
        val seen = mutableListOf<HeartbeatEntity>()
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        val peerDao = mock(PeerDao::class.java, Answer { if (it.method.name == "getPeer") peer else Unit })
        val heartbeatDao = mock(HeartbeatDao::class.java, Answer {
            when (it.method.name) {
                "countByDeviceAndTimestamp" -> 0
                "getLatestHeartbeat" -> latest
                else -> Unit
            }
        })
        val prefs = mock(AppPreferences::class.java, Answer { Unit })
        LocationEvents(
            context = RuntimeEnvironment.getApplication(),
            heartbeatDao = heartbeatDao,
            peerDao = peerDao,
            prefs = prefs,
            geofenceEngine = mock(GeofenceEngine::class.java, Answer {
                if (it.method.name == "evaluate") seen += it.getArgument<HeartbeatEntity>(0)
                Unit
            }),
            proximityEngine = mock(ProximityEngine::class.java, Answer { Unit }),
            notificationManager = mock(NotificationManager::class.java),
            heartbeatStore = HeartbeatStore(heartbeatDao, prefs),
            notificationHistory = mock(com.locapeer.notifications.NotificationHistory::class.java),
            notificationRecordDao = mock(com.locapeer.data.dao.NotificationRecordDao::class.java),
        ).processEvent(
            NostrEvent(
                id = "beat", pubkey = alex, createdAt = sentAt / 1000, kind = NostrEventKind.HEARTBEAT, tags = emptyList(),
                content = Json.encodeToString(
                    HeartbeatPayload(
                        deviceId = alex, displayName = "Alex", timestamp = Instant.ofEpochMilli(sentAt).toString(),
                        lat = 1.0, lng = 1.0, accuracy = 5f, battery = 50, motionState = "WALKING",
                        expectedIntervalSeconds = 60, positionAgeSeconds = positionAgeSeconds, pinEmoji = pinEmoji
                    )
                )
            )
        )
        seen
    }

    @Test fun `a recent position is judged at the time the person was there`() =
        assertEquals(sentAt - 60_000L, evaluated(positionAgeSeconds = 60).single().positionTimeMs)

    @Test fun `an old position sent just now is not judged`() =
        assertTrue(evaluated(positionAgeSeconds = 20 * 60).isEmpty())

    @Test fun `only a real emoji is taken from a contact`() {
        assertEquals("🐶", evaluated(positionAgeSeconds = 0, pinEmoji = "🐶").single().pinEmoji)
        assertEquals("", evaluated(positionAgeSeconds = 0, pinEmoji = "Call me").single().pinEmoji)
    }

    /** The last position before this one, stamped [aheadMs] later than it was received. */
    private fun latest(aheadMs: Long) = HeartbeatEntity(
        deviceId = alex, displayName = "Alex", timestamp = sentAt - 60_000 + aheadMs, receivedAt = sentAt - 60_000,
        lat = 0.0, lng = 0.0, accuracy = 5f, battery = 50, motionState = "WALKING", expectedIntervalSeconds = 60
    )

    @Test fun `a contact whose clock was ahead is judged again as soon as it is right`() =
        assertEquals(1, evaluated(positionAgeSeconds = 0, latest = latest(aheadMs = 40 * 60_000)).size)

    @Test fun `a position that arrives after a newer one is still not judged`() =
        assertTrue(evaluated(positionAgeSeconds = 0, latest = latest(aheadMs = 61_000)).isEmpty())
}

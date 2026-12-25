package com.locapeer.subscriber

import android.app.Application
import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.beacon.HeartbeatPayload
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.proximity.ProximityEngine
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

/** An SOS brings an archived contact back, but a replay of one from before the archiving doesn't. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SosUnarchiveTest {
    private val alex = "a".repeat(64)
    // Old enough that no alert is raised, so only the archive is in play.
    private val sentAt = System.currentTimeMillis() - 24 * 60 * 60_000L

    private fun unarchivedBySos(archivedAt: Long, archived: Boolean = true): Int = runBlocking {
        var unarchived = 0
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "", locationRole = "NONE",
            isArchived = archived, archivedAt = archivedAt
        )
        val peerDao = mock(PeerDao::class.java, Answer {
            when (it.method.name) {
                "getPeer" -> peer
                "unarchive" -> { unarchived++; Unit }
                else -> Unit
            }
        })
        val heartbeatDao = mock(HeartbeatDao::class.java, Answer {
            if (it.method.name == "countByDeviceAndTimestamp") 0 else Unit
        })
        val prefs = mock(AppPreferences::class.java, Answer { Unit })
        LocationEvents(
            context = RuntimeEnvironment.getApplication(),
            heartbeatDao = heartbeatDao,
            peerDao = peerDao,
            prefs = prefs,
            geofenceEngine = mock(GeofenceEngine::class.java),
            proximityEngine = mock(ProximityEngine::class.java),
            notificationManager = mock(NotificationManager::class.java),
            heartbeatStore = HeartbeatStore(heartbeatDao, prefs),
            notificationHistory = mock(com.locapeer.notifications.NotificationHistory::class.java),
            notificationRecordDao = mock(com.locapeer.data.dao.NotificationRecordDao::class.java),
        ).processEvent(
            NostrEvent(
                id = "sos", pubkey = alex, createdAt = sentAt / 1000, kind = NostrEventKind.SOS_ALERT, tags = emptyList(),
                content = Json.encodeToString(
                    HeartbeatPayload(
                        deviceId = alex, displayName = "Alex", timestamp = Instant.ofEpochMilli(sentAt).toString(),
                        lat = 1.0, lng = 1.0, accuracy = 5f, battery = 50, motionState = "WALKING",
                        expectedIntervalSeconds = 60
                    )
                )
            )
        )
        unarchived
    }

    @Test fun `an SOS sent after the archiving brings the contact back`() =
        assertEquals(1, unarchivedBySos(archivedAt = sentAt - 1))

    @Test fun `an SOS from before the archiving does not`() = assertEquals(0, unarchivedBySos(archivedAt = sentAt + 1))

    @Test fun `a contact who is not archived is not written`() =
        assertEquals(0, unarchivedBySos(archivedAt = 0, archived = false))
}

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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A heartbeat sent just now can still carry an old position, which must not raise an area alert. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class StalePositionAlertTest {
    private val alex = "a".repeat(64)
    private val sentAt = System.currentTimeMillis()

    @Test fun `failed arrival and tracking notifications are attempted again`() = runBlocking {
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        val dao = mock(HeartbeatDao::class.java, Answer { Unit })
        val prefs = mock(AppPreferences::class.java, Answer {
            if (it.method.name == "getSettings") flowOf(com.locapeer.settings.AppSettings(notifyOnTrackingAlerts = true)) else Unit
        })
        var failPost = true
        var posted = 0
        val events = LocationEvents(
            RuntimeEnvironment.getApplication(), dao,
            mock(PeerDao::class.java, Answer { if (it.method.name == "getPeer") peer else Unit }), prefs,
            mock(GeofenceEngine::class.java), mock(ProximityEngine::class.java),
            mock(NotificationManager::class.java), HeartbeatStore(dao, prefs),
            mock(com.locapeer.notifications.NotificationHistory::class.java, Answer {
                if (it.method.name == "post") {
                    if (failPost) error("post failed")
                    posted++
                }
                null
            }), mock(com.locapeer.data.dao.NotificationRecordDao::class.java),
        )
        val arrival = NostrEvent(
            id = "arrival-retry", pubkey = alex, createdAt = sentAt / 1000,
            kind = NostrEventKind.ARRIVAL, tags = emptyList(),
            content = Json.encodeToString(com.locapeer.geofence.ArrivalPayload("Home", true, sentAt))
        )
        val tracking = NostrEvent(
            id = "tracking-retry", pubkey = alex, createdAt = sentAt / 1000,
            kind = NostrEventKind.TRACKING_ALERT, tags = emptyList(),
            content = Json.encodeToString(TrackingAlertPayload("PROXIMITY", triggerName = "Alex"))
        )
        for (event in listOf(arrival, tracking)) {
            failPost = true
            try {
                if (event.kind == NostrEventKind.ARRIVAL) events.processArrival(event) else events.processTrackingAlert(event)
                fail("Expected a notification failure")
            } catch (e: IllegalStateException) {
                assertEquals("post failed", e.message)
            }
            failPost = false
            if (event.kind == NostrEventKind.ARRIVAL) events.processArrival(event) else events.processTrackingAlert(event)
        }
        assertEquals(2, posted)
    }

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

    @Test fun `a failed or slow alert costs neither the position nor the events after it`() = runBlocking {
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        val peerDao = mock(PeerDao::class.java, Answer { if (it.method.name == "getPeer") peer else Unit })
        val heartbeatDao = mock(HeartbeatDao::class.java, Answer {
            when (it.method.name) {
                "countByDeviceAndTimestamp" -> 0
                "getLatestHeartbeat" -> null
                else -> Unit
            }
        })
        val prefs = mock(AppPreferences::class.java, Answer { Unit })
        var geofenceCalls = 0
        val proximityAsked = CountDownLatch(1)
        val ownFix = CountDownLatch(1)
        val store = HeartbeatStore(heartbeatDao, prefs)
        val events = LocationEvents(
            RuntimeEnvironment.getApplication(), heartbeatDao, peerDao, prefs,
            mock(GeofenceEngine::class.java, Answer {
                if (it.method.name == "evaluate" && ++geofenceCalls == 1) error("database unavailable")
                Unit
            }),
            mock(ProximityEngine::class.java, Answer {
                if (it.method.name == "evaluate") {
                    proximityAsked.countDown()
                    ownFix.await(10, TimeUnit.SECONDS)
                }
                Unit
            }),
            mock(NotificationManager::class.java), store,
            mock(com.locapeer.notifications.NotificationHistory::class.java),
            mock(com.locapeer.data.dao.NotificationRecordDao::class.java),
        )
        val event = NostrEvent(
            id = "retry", pubkey = alex, createdAt = sentAt / 1000, kind = NostrEventKind.HEARTBEAT,
            tags = emptyList(), content = Json.encodeToString(
                HeartbeatPayload(
                    deviceId = alex, displayName = "Alex", timestamp = Instant.ofEpochMilli(sentAt).toString(),
                    lat = 1.0, lng = 1.0, accuracy = 5f, battery = 50, motionState = "WALKING",
                    expectedIntervalSeconds = 60
                )
            )
        )
        try {
            // Returns although the proximity check still waits for an own fix.
            withTimeout(5_000) { events.processEvent(event) }
            assertEquals(1, geofenceCalls)
            assertEquals(sentAt, store.latestPending(alex)?.timestamp)
            assertTrue("A failed area alert must not skip proximity", proximityAsked.await(5, TimeUnit.SECONDS))
        } finally {
            ownFix.countDown()
        }
    }

    @Test fun `a failed SOS alert leaves the event to be replayed`() = runBlocking {
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        val heartbeatDao = mock(HeartbeatDao::class.java, Answer {
            when (it.method.name) {
                "countByDeviceAndTimestamp" -> 0
                "getLatestHeartbeat" -> null
                else -> Unit
            }
        })
        val prefs = mock(AppPreferences::class.java, Answer { Unit })
        var posts = 0
        val store = HeartbeatStore(heartbeatDao, prefs)
        val events = LocationEvents(
            RuntimeEnvironment.getApplication(), heartbeatDao,
            mock(PeerDao::class.java, Answer { if (it.method.name == "getPeer") peer else Unit }), prefs,
            mock(GeofenceEngine::class.java), mock(ProximityEngine::class.java),
            mock(NotificationManager::class.java), store,
            mock(com.locapeer.notifications.NotificationHistory::class.java, Answer {
                if (it.method.name == "post" && ++posts == 1) error("post failed")
                null
            }),
            mock(com.locapeer.data.dao.NotificationRecordDao::class.java),
        )
        val sos = NostrEvent(
            id = "sos", pubkey = alex, createdAt = sentAt / 1000, kind = NostrEventKind.SOS_ALERT,
            tags = emptyList(), content = Json.encodeToString(
                HeartbeatPayload(
                    deviceId = alex, displayName = "Alex", timestamp = Instant.ofEpochMilli(sentAt).toString(),
                    lat = 1.0, lng = 1.0, accuracy = 5f, battery = 50, motionState = "WALKING",
                    expectedIntervalSeconds = 60
                )
            )
        )
        try {
            events.processEvent(sos)
            fail("A failed SOS alert must be reported")
        } catch (e: IllegalStateException) {
            assertEquals("post failed", e.message)
        }
        assertEquals(null, store.latestPending(alex))
        events.processEvent(sos)
        assertEquals(2, posts)
        assertEquals(sentAt, store.latestPending(alex)?.timestamp)
    }

    @Test fun `malformed location input is ignored`() = runBlocking {
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        val peerDao = mock(PeerDao::class.java, Answer { if (it.method.name == "getPeer") peer else Unit })
        val dao = mock(HeartbeatDao::class.java)
        val prefs = mock(AppPreferences::class.java)
        val events = LocationEvents(
            RuntimeEnvironment.getApplication(), dao, peerDao, prefs, mock(GeofenceEngine::class.java),
            mock(ProximityEngine::class.java), mock(NotificationManager::class.java), HeartbeatStore(dao, prefs),
            mock(com.locapeer.notifications.NotificationHistory::class.java),
            mock(com.locapeer.data.dao.NotificationRecordDao::class.java),
        )
        val badTime = HeartbeatPayload(
            deviceId = alex, displayName = "Alex", timestamp = "bad time", lat = 1.0, lng = 1.0,
            accuracy = 5f, battery = 50, motionState = "WALKING", expectedIntervalSeconds = 60
        )
        for (content in listOf("{", Json.encodeToString(badTime))) {
            events.processEvent(NostrEvent("bad", alex, sentAt / 1000, NostrEventKind.HEARTBEAT, emptyList(), content))
        }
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

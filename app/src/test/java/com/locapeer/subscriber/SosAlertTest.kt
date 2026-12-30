package com.locapeer.subscriber

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.beacon.HeartbeatPayload
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.NotificationRecordDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.notifications.NotificationHistory
import com.locapeer.proximity.ProximityEngine
import com.locapeer.settings.AppPreferences
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sos.SosEndedPayload
import com.locapeer.util.DisplayFormat
import kotlinx.coroutines.flow.first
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

/** What a contact is shown when an SOS arrives, on time or late. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SosAlertTest {
    private val alex = "a".repeat(64)
    private val minute = 60_000L
    private val now = System.currentTimeMillis()

    /** The alerts shown, in order, and whether each went into the notification history. */
    private val shown = mutableListOf<Pair<Notification, Boolean>>()
    private val stored = mutableListOf<HeartbeatEntity>()
    private var archivedAt = 0L
    private var failPost = false

    private val heartbeatDao = mock(HeartbeatDao::class.java, Answer { call ->
        when (call.method.name) {
            "countByDeviceAndTimestamp" -> stored.count { it.timestamp == call.getArgument<Long>(1) }
            "getLatestHeartbeat" -> stored.maxByOrNull { it.timestamp }
            else -> Unit
        }
    })
    private val prefs = mock(AppPreferences::class.java, Answer { Unit })
    private val events = LocationEvents(
        context = RuntimeEnvironment.getApplication(),
        heartbeatDao = heartbeatDao,
        peerDao = mock(PeerDao::class.java, Answer {
            if (it.method.name == "getPeer") PeerEntity(
                deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "", locationRole = "NONE",
                isArchived = archivedAt > 0, archivedAt = archivedAt
            ) else Unit
        }),
        prefs = prefs,
        geofenceEngine = mock(GeofenceEngine::class.java, Answer { Unit }),
        proximityEngine = mock(ProximityEngine::class.java, Answer { Unit }),
        notificationManager = mock(NotificationManager::class.java),
        heartbeatStore = HeartbeatStore(heartbeatDao, prefs),
        notificationHistory = mock(NotificationHistory::class.java, Answer {
            if (it.method.name == "post") {
                if (failPost) error("notification failed")
                shown += it.getArgument<Notification>(2) to it.getArgument<Boolean>(5)
            }
            null
        }),
        notificationRecordDao = mock(NotificationRecordDao::class.java),
    )

    private fun receive(sentAt: Long, positionAgeSeconds: Long = 0, kind: Int = NostrEventKind.SOS_ALERT) = runBlocking {
        events.processEvent(
            NostrEvent(
                id = "e$sentAt", pubkey = alex, createdAt = sentAt / 1000, kind = kind, tags = emptyList(),
                content = Json.encodeToString(
                    HeartbeatPayload(
                        deviceId = alex, displayName = "Alex", timestamp = Instant.ofEpochMilli(sentAt).toString(),
                        lat = 1.0, lng = 2.0, accuracy = 5f, battery = 50, motionState = "WALKING",
                        expectedIntervalSeconds = 15, positionAgeSeconds = positionAgeSeconds
                    )
                )
            )
        )
    }

    private fun receiveEnd(endedAt: Long, quietUntilMs: Long = 0) = runBlocking {
        events.processSosEnded(
            NostrEvent(
                id = "end$endedAt", pubkey = alex, createdAt = endedAt / 1000, kind = NostrEventKind.SOS_ENDED,
                tags = emptyList(), content = Json.encodeToString(SosEndedPayload(alex, endedAt, 300, quietUntilMs))
            )
        )
    }

    private fun titles() = shown.map { it.first.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test fun `every repeat updates the alert, but only the first goes into the history`() {
        for (ago in listOf(30_000L, 15_000L, 0L)) receive(now - ago)
        assertEquals(listOf(true, false, false), shown.map { it.second })
        assertEquals("Alex has activated SOS at (1.0, 2.0)", shown.last().first.text())
        assertEquals(now, shown.last().first.`when`)
    }

    @Test fun `an older repeat that arrives after a newer one doesn't replace it`() {
        receive(now)
        receive(now - 15_000)
        assertEquals(listOf(now), shown.map { it.first.`when` })
    }

    @Test fun `an SOS that arrives hours late alerts once, with its time`() {
        val sentAt = now - 5 * 60 * minute
        receive(sentAt)
        for (i in 1..3) receive(sentAt - i * 15_000)
        val (alert, remembered) = shown.single()
        assertTrue(remembered)
        assertEquals(sentAt, alert.`when`)
        assertEquals(
            "Alex has activated SOS at (1.0, 2.0)\nLast seen: ${DisplayFormat.dateAndTime(sentAt)}", alert.text()
        )
    }

    @Test fun `a late SOS alerts even if they have sent regular updates since`() {
        stored += HeartbeatEntity(
            deviceId = alex, displayName = "Alex", timestamp = now - minute, lat = 1.0, lng = 1.0, accuracy = 5f,
            battery = 50, motionState = "WALKING", expectedIntervalSeconds = 60
        )
        receive(now - 5 * minute)
        receive(now - 60 * minute)
        assertEquals(listOf(now - 5 * minute), shown.map { it.first.`when` })
    }

    @Test fun `the last known position is shown with its age`() {
        receive(now, positionAgeSeconds = 3600)
        assertEquals(
            "Alex has activated SOS at (1.0, 2.0)\nLast seen: ${DisplayFormat.dateAndTime(now - 60 * minute)}",
            shown.single().first.text()
        )
    }

    @Test fun `an SOS from before the contact was archived doesn't alert late`() {
        archivedAt = now - 60 * minute
        receive(now - 120 * minute)
        assertTrue(shown.isEmpty())
        receive(now - 30 * minute)
        assertEquals(1, shown.size)
    }

    @Test fun `the end of an SOS replaces its alert, and a repeat that comes after it is not shown`() {
        receive(now - 30_000)
        receiveEnd(now - 10_000)
        receiveEnd(now - 10_000)
        receive(now - 15_000)
        assertEquals(listOf("SOS from Alex!", "SOS ended: Alex"), titles())
        // Raised again at once: a new SOS, in the history too.
        receive(now)
        assertEquals("SOS from Alex!", titles().last())
        assertEquals(listOf(true, true, true), shown.map { it.second })
    }

    @Test fun `a failed late SOS notification remains eligible for replay`() {
        val sentAt = now - 60 * minute
        failPost = true
        try {
            receive(sentAt)
            throw AssertionError("Expected notification failure")
        } catch (e: IllegalStateException) {
            assertEquals("notification failed", e.message)
        }
        failPost = false
        receive(sentAt)
        assertEquals(listOf("SOS from Alex!"), titles())
    }

    @Test fun `a failed SOS end notification remains eligible for replay`() {
        failPost = true
        try {
            receiveEnd(now)
            throw AssertionError("Expected notification failure")
        } catch (e: IllegalStateException) {
            assertEquals("notification failed", e.message)
        }
        failPost = false
        receiveEnd(now)
        assertEquals(listOf("SOS ended: Alex"), titles())
    }

    @Test fun `an SOS that began and ended while this phone was off is told once`() {
        receiveEnd(now - 60 * minute)
        receive(now - 61 * minute)
        assertEquals(listOf("SOS ended: Alex"), titles())
        assertEquals(now - 60 * minute, shown.single().first.`when`)
    }

    @Test fun `an end with an impossible date is too old to tell`() {
        receiveEnd(Long.MIN_VALUE)
        assertTrue(shown.isEmpty())
    }

    @Test fun `the end of an earlier SOS leaves the alert of a new one`() {
        receive(now)
        receiveEnd(now - 60 * minute)
        assertEquals(listOf("SOS from Alex!"), titles())
    }

    @Test fun `the end says if updates stop, which the SOS had taken back`() {
        receive(now - 30_000)
        receiveEnd(now, quietUntilMs = SharingSchedule.QUIET_INDEFINITELY)
        assertEquals(
            SharingSchedule.QUIET_INDEFINITELY, PeerQuietPeriods.quietUntil(RuntimeEnvironment.getApplication(), alex)
        )
    }

    private fun sos(sentAt: Long, receivedAt: Long = sentAt) = HeartbeatEntity(
        deviceId = alex, displayName = "", timestamp = sentAt, receivedAt = receivedAt, lat = 1.0, lng = 1.0,
        accuracy = 5f, battery = 50, motionState = "WALKING", expectedIntervalSeconds = 15, isSos = true
    )

    @Test fun `an ended SOS no longer counts as one on the map`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(listOf(sos(now)).withSosEnds(SosEnds.observe(context).first()).single().isSos)
        receiveEnd(now)
        val ends = SosEnds.observe(context).first()
        val over = listOf(sos(now - 5_000)).withSosEnds(ends).single()
        assertEquals(false to 300L, over.isSos to over.expectedIntervalSeconds)
        assertTrue(listOf(sos(now + 5_000)).withSosEnds(ends).single().isSos)
    }

    @Test fun `a new SOS counts even if the sender's clock was ahead when the last one ended`() {
        val end = SosEnd(endedAtMs = now + 40 * minute, receivedAtMs = now, intervalSeconds = 300)
        assertTrue("the SOS that ended", end.covers(now + 39 * minute, receivedAtMs = now - minute))
        assertEquals(false, end.covers(now + 10 * minute, receivedAtMs = now + 10 * minute))
    }

    @Test fun `a new SOS goes into the history again`() {
        val first = ShownSos(sentAtMs = now - 40 * minute, shownAtMs = now - 40 * minute)
        assertEquals(SosAlert(remember = true), nextSosAlert(first, now, now, isFresh = true))
        // One that came late, then a new one soon after.
        val late = ShownSos(sentAtMs = now - 300 * minute, shownAtMs = now - minute)
        assertEquals(SosAlert(remember = true), nextSosAlert(late, now, now, isFresh = true))
    }

    @Test fun `a sender's clock that ran ahead doesn't silence their next SOS`() {
        val ahead = ShownSos(sentAtMs = now + 60 * minute, shownAtMs = now - minute)
        assertEquals(SosAlert(remember = false), nextSosAlert(ahead, now, now, isFresh = true))
        assertEquals(null, nextSosAlert(ahead, now - 20 * minute, now, isFresh = false))
    }
}

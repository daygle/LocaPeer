package com.locapeer.geofence

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.robolectric.shadows.ShadowSystemClock

/** From stored setup and location fixes to the events that leave the device. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class ArrivalAnnouncerTest {
    private val sent = LinkedBlockingQueue<NostrEvent>()
    private lateinit var db: AppDatabase
    private lateinit var announcer: ArrivalAnnouncer

    private val friend = "b".repeat(64)
    private val paused = "c".repeat(64)
    private val notChosen = "d".repeat(64)

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java
        ).build()
        listOf(friend, paused, notChosen).forEach {
            // Messaging-only contacts: telling them must not need location sharing.
            db.peerDao().upsertPeer(PeerEntity(it, it.take(3), it, "", PeerEntity.ROLE_NONE))
        }
        db.peerSharingConfigDao().upsert(PeerSharingConfig(paused, sharingEnabled = false))
        db.geofenceDao().upsert(GeofenceEntity("home", "Home", 0.0, 0.0, 150))

        val keys = mock(KeyManager::class.java)
        `when`(keys.ensureKeypair()).thenReturn("1".repeat(64) to "a".repeat(64))
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings()))
        val relay = mock(NostrRelayClient::class.java) { call ->
            if (call.method.name == "publishEvent") sent += call.getArgument<NostrEvent>(0)
            null
        }
        announcer = ArrivalAnnouncer(
            db.geofenceAnnouncementDao(), db.peerDao(), db.peerSharingConfigDao(), prefs, keys, CryptoUtils(), relay
        )
    }

    @After
    fun tearDown() = db.close()

    private fun tell(vararg recipients: String) = runBlocking {
        db.geofenceAnnouncementDao().replaceForGeofence(
            "home", recipients.map { GeofenceAnnouncementEntity("home", it, "BOTH") }
        )
    }

    private fun fix(lat: Double) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        announcer.onOwnFix(lat, 0.0, 10f, SystemClock.elapsedRealtimeNanos())
    }

    /** The setup is read in the background: waits until it has been noticed. */
    private fun awaitAreas(loaded: Boolean) {
        val areas = ArrivalAnnouncer::class.java.getDeclaredField("areas").apply { isAccessible = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ((areas.get(announcer) as List<*>).isNotEmpty() != loaded) {
            assertTrue("the setup was not noticed", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    /** Comes home once, and returns what was sent about it. */
    private fun arriveHome(): NostrEvent? {
        awaitAreas(loaded = true)
        fix(0.05); fix(0.05); fix(0.0); fix(0.0)
        return sent.poll(10, TimeUnit.SECONDS)
    }

    @Test
    fun `only chosen contacts who are not paused are told, without coordinates`() {
        tell(friend, paused)
        val event = arriveHome()!!
        assertEquals(NostrEventKind.ARRIVAL, event.kind)
        assertEquals(friend, event.tags.first { it[0] == "p" }[1])
        val payload = Json.decodeFromString<ArrivalPayload>(event.content)
        assertEquals("Home", payload.areaName)
        assertTrue(payload.arrived)
        assertFalse(event.content.contains("lat"))
        assertNull(sent.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `nobody is told once the last contact is cleared or removed`() {
        tell(friend)
        assertTrue(arriveHome() != null)
        runBlocking {
            db.geofenceAnnouncementDao().deleteForRecipient(friend)
            assertTrue(db.geofenceAnnouncementDao().observeAll().first().isEmpty())
        }
        awaitAreas(loaded = false)
        fix(0.05); fix(0.05); fix(0.0); fix(0.0)
        assertNull(sent.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `an old cached fix is not taken for the current position`() {
        tell(friend)
        assertTrue(arriveHome() != null)
        repeat(2) {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
            announcer.onOwnFix(0.05, 0.0, 10f, SystemClock.elapsedRealtimeNanos() - 180_000_000_000L)
        }
        assertNull(sent.poll(300, TimeUnit.MILLISECONDS))
    }
}

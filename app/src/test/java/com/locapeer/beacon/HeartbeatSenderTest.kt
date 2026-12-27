package com.locapeer.beacon

import android.app.Application
import android.app.NotificationManager
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.ReadingStatus
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.map.PinStyle
import com.locapeer.map.observePinStyle
import com.locapeer.map.pinStyle
import com.locapeer.map.pinSymbol
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind.HEARTBEAT
import com.locapeer.nostr.NostrEventKind.SOS_ALERT
import com.locapeer.nostr.NostrEventKind.SOS_ENDED
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.notifications.NotificationHistory
import com.locapeer.proximity.ProximityEngine
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sos.SosDelivery
import com.locapeer.sos.SosEndedPayload
import com.locapeer.subscriber.HeartbeatStore
import com.locapeer.subscriber.LocationEvents
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import org.robolectric.annotation.GraphicsMode

/** Who is sent what from one reading. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeartbeatSenderTest {
    private val sosContact = "a".repeat(64)
    private val friend = "c".repeat(64)
    private val ann = "b".repeat(64)
    private val paused = "d".repeat(64)

    private val configs = mutableListOf(
        PeerSharingConfig(peerDeviceId = sosContact, isSosContact = true),
        PeerSharingConfig(peerDeviceId = paused, sharingEnabled = false),
    )
    private val delivery = SosDelivery(mock(NostrRelayClient::class.java, Answer { MutableSharedFlow<String>() }))

    private inner class Phone(
        val online: Boolean = true, val storageFull: Boolean = false, val settings: AppSettings = AppSettings()
    ) {
        /** Each event sent, and whether it waits in the outbox when it can't be delivered. */
        val sent = mutableListOf<Pair<NostrEvent, Boolean>>()
        val intervals = AdaptiveIntervalManager(LiveViewRegistry())

        private val sender = HeartbeatSender(
            context = RuntimeEnvironment.getApplication(),
            keyManager = mock(KeyManager::class.java, Answer { "1".repeat(64) to ann }),
            crypto = CryptoUtils(),
            relayClient = mock(NostrRelayClient::class.java, Answer {
                when (it.method.name) {
                    "isOnline" -> online
                    "publishEvent" -> { sent += it.getArgument<NostrEvent>(0) to it.getArgument(1); null }
                    else -> null
                }
            }),
            peerDao = mock(PeerDao::class.java, Answer {
                flowOf(listOf(sosContact, friend, paused).map { id ->
                    PeerEntity(
                        deviceId = id, displayName = "", publicKeyHex = id, relayUrl = "",
                        locationRole = PeerEntity.ROLE_SEND_RECEIVE
                    )
                })
            }),
            sharingConfigDao = mock(PeerSharingConfigDao::class.java, Answer {
                configs.toList()
            }),
            heartbeatDao = mock(HeartbeatDao::class.java, Answer {
                if (storageFull) throw IllegalStateException("disk full") else Unit
            }),
            prefs = mock(AppPreferences::class.java, Answer { flowOf(settings) }),
            intervalManager = intervals,
            sosDelivery = delivery,
        )

        fun endSos(onlyAlerted: Boolean = false) = apply { runBlocking { sender.sendSosEnded(onlyAlerted) } }

        fun send(
            isSos: Boolean = false, regularDuringSos: Boolean = false, live: Boolean = false,
            hasFix: Boolean = true, status: ReadingStatus = ReadingStatus.ACCEPTED
        ) = apply {
            intervals.setSosMode(isSos)
            val reading = HeartbeatReading(
                lat = 1.0, lng = 1.0, accuracy = 5f, speed = 0f, bearing = 0f, altitude = 0.0,
                capturedAt = 1_000L, provider = "gps", fixAgeSeconds = 0L, stationary = false, hasFix = hasFix,
                motionStateLabel = "WALKING", attemptTimeMs = System.currentTimeMillis(), captureOffsetMinutes = 0,
                battery = 80, isSos = isSos, cadencePulse = !live, livePulse = live,
                liveViewers = if (live) setOf(friend) else emptySet(),
                verdict = QualityVerdict(status, null), regularDuringSos = regularDuringSos,
            )
            runBlocking { sender.send(reading, awaitingFreshFix = { false }, tempShareRunning = { false }) }
        }

        fun kinds() = sent.associate { (event, _) -> event.tags.first { it[0] == "p" }[1] to event.kind }
        fun ended() = Json.decodeFromString<SosEndedPayload>(sent.single { it.first.kind == SOS_ENDED }.first.content)
        fun payload(kind: Int) =
            Json.decodeFromString<HeartbeatPayload>(sent.single { it.first.kind == kind }.first.content)
    }

    /** The phone of [id], who has the sender as a contact and knows of them only what [arrive]s. */
    private inner class ContactPhone(private val id: String) : AutoCloseable {
        private val db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), AppDatabase::class.java
        ).allowMainThreadQueries().build()
        private val prefs = mock(AppPreferences::class.java, Answer { Unit })
        private val events = LocationEvents(
            context = RuntimeEnvironment.getApplication(),
            heartbeatDao = db.heartbeatDao(),
            peerDao = db.peerDao(),
            prefs = prefs,
            geofenceEngine = mock(GeofenceEngine::class.java, Answer { Unit }),
            proximityEngine = mock(ProximityEngine::class.java, Answer { Unit }),
            notificationManager = mock(NotificationManager::class.java),
            heartbeatStore = HeartbeatStore(db.heartbeatDao(), prefs),
            notificationHistory = mock(NotificationHistory::class.java),
            notificationRecordDao = db.notificationRecordDao(),
        )

        init {
            runBlocking {
                db.peerDao().upsertPeer(PeerEntity(ann, "Ann", ann, "", PeerEntity.ROLE_SEND_RECEIVE))
            }
        }

        /** Takes in what [phone] sent this contact, and says how the chat list and the map then show Ann. */
        fun arrive(phone: Phone, expected: PinStyle) = runBlocking {
            val event = phone.sent.map { it.first }.last { listOf("p", id) in it.tags }
            events.processEvent(event)
            withTimeout(10_000) {
                // Its own page and chat, then the chat list, contacts page and map.
                db.heartbeatDao().observePinStyle(ann).first { it == expected }
                db.heartbeatDao().getLatestHeartbeatPerDevice().first { it.singleOrNull()?.pinStyle == expected }
            }
            pinSymbol("Ann", expected.emoji)
        }

        override fun close() = db.close()
    }

    @Test fun `every contact sees the emoji, its change and its removal`() {
        val phones = listOf(sosContact, friend).map { ContactPhone(it) }
        for ((emoji, shown) in listOf("🐶" to "🐶", "👨‍👩‍👧" to "👨‍👩‍👧", "" to "A")) {
            val hers = Phone(settings = AppSettings(pinColor = "#1976D2", pinEmoji = emoji)).send()
            phones.forEach { assertEquals(shown, it.arrive(hers, PinStyle("#1976D2", emoji))) }
        }
        phones.forEach { it.close() }
    }

    @Test fun `a full disk stops neither an SOS nor a regular update`() {
        assertEquals(mapOf(sosContact to SOS_ALERT), Phone(storageFull = true).send(isSos = true).kinds())
        assertEquals(
            mapOf(sosContact to HEARTBEAT, friend to HEARTBEAT), Phone(storageFull = true).send().kinds()
        )
    }

    @Test fun `a regular update waits in the outbox while offline, a live one is dropped`() {
        val offline = Phone(online = false).send()
        assertEquals(setOf(sosContact, friend), offline.kinds().keys)
        assertTrue(offline.sent.all { (_, queued) -> queued })

        assertEquals(emptyMap<String, Int>(), Phone(online = false).send(live = true).kinds())
        assertEquals(mapOf(friend to HEARTBEAT), Phone().send(live = true).kinds())
    }

    @Test fun `in an SOS the other contacts get their regular update when it is due`() {
        assertEquals(mapOf(sosContact to SOS_ALERT), Phone().send(isSos = true).kinds())

        val due = Phone().send(isSos = true, regularDuringSos = true)
        assertEquals(mapOf(sosContact to SOS_ALERT, friend to HEARTBEAT), due.kinds())
        assertTrue(due.payload(SOS_ALERT).isSos)
        assertEquals(15L, due.payload(SOS_ALERT).expectedIntervalSeconds)
        // Nothing in it gives the SOS away.
        assertFalse(due.payload(HEARTBEAT).isSos)
        assertEquals(5 * 60L, due.payload(HEARTBEAT).expectedIntervalSeconds)
    }

    @Test fun `only the SOS contacts are told that the SOS ended, once its last alert is out`() {
        val phone = Phone(online = false).send(isSos = true).endSos()
        assertEquals(listOf(SOS_ALERT, SOS_ENDED), phone.sent.map { it.first.kind })
        assertEquals(mapOf(sosContact to SOS_ENDED), phone.kinds())
        assertTrue("it waits in the outbox while offline", phone.sent.last().second)
        val lastAlert = Instant.parse(phone.payload(SOS_ALERT).timestamp).toEpochMilli()
        assertTrue(phone.ended().endedAtMs >= lastAlert)
    }

    @Test fun `one who stops being an SOS contact during it is told that it ended, once`() {
        val phone = Phone().send(isSos = true)
        configs[0] = PeerSharingConfig(peerDeviceId = sosContact, isSosContact = false)
        phone.send(isSos = true).send(isSos = true).endSos()
        assertEquals(listOf(SOS_ALERT, SOS_ENDED), phone.sent.map { it.first.kind })
        assertEquals(mapOf(sosContact to SOS_ENDED), phone.kinds())
    }

    @Test fun `one unmarked after the app restarted during the SOS is told too`() {
        val _ = Phone().send(isSos = true)
        configs[0] = PeerSharingConfig(peerDeviceId = sosContact, isSosContact = false)
        assertEquals(mapOf(sosContact to SOS_ENDED), Phone().send(isSos = true).kinds())
        // Told once.
        assertEquals(emptyMap<String, Int>(), Phone().send(isSos = true).endSos().kinds())
    }

    @Test fun `if the app stopped before the end was sent, those alerted are told at the next start`() {
        assertEquals(emptyMap<String, Int>(), Phone().endSos(onlyAlerted = true).kinds())
        val _ = Phone().send(isSos = true)
        assertEquals(mapOf(sosContact to SOS_ENDED), Phone().endSos(onlyAlerted = true).kinds())
        assertEquals(emptyMap<String, Int>(), Phone().endSos(onlyAlerted = true).kinds())
    }

    @Test fun `an SOS without a position to send is known`() {
        val phone = Phone().send(isSos = true, hasFix = false)
        assertFalse(delivery.state.value.hasPosition)
        phone.send(isSos = true)
        assertTrue(delivery.state.value.hasPosition)
        phone.send(isSos = true, status = ReadingStatus.REJECTED)
        assertFalse(delivery.state.value.hasPosition)
        assertEquals(1, phone.sent.size)
    }

    @Test fun `one unmarked just before the SOS is switched off is told too`() {
        val phone = Phone().send(isSos = true)
        configs[0] = PeerSharingConfig(peerDeviceId = sosContact, isSosContact = false)
        assertEquals(mapOf(sosContact to SOS_ENDED), phone.endSos().kinds())
    }

    @Test fun `the end of an SOS says whether regular updates follow`() {
        val sharing = Phone().endSos().ended()
        assertEquals(5 * 60L, sharing.expectedIntervalSeconds)
        assertEquals(0L, sharing.quietUntilMs)
        assertEquals(
            SharingSchedule.QUIET_INDEFINITELY,
            Phone(settings = AppSettings(heartbeatEnabled = false)).endSos().ended().quietUntilMs
        )
    }

    @Test fun `an SOS without a fix can use the last position in our own history`() {
        fun lastPosition(row: () -> HeartbeatEntity?) = runBlocking {
            HeartbeatSender(
                context = RuntimeEnvironment.getApplication(),
                keyManager = mock(KeyManager::class.java, Answer { "1".repeat(64) to ann }),
                crypto = CryptoUtils(),
                relayClient = mock(NostrRelayClient::class.java),
                peerDao = mock(PeerDao::class.java),
                sharingConfigDao = mock(PeerSharingConfigDao::class.java),
                heartbeatDao = mock(HeartbeatDao::class.java, Answer {
                    if (it.method.name == "getLatestHeartbeat" && it.arguments[0] == "b".repeat(64)) row() else null
                }),
                prefs = mock(AppPreferences::class.java),
                intervalManager = AdaptiveIntervalManager(LiveViewRegistry()),
                sosDelivery = delivery,
            ).lastOwnPosition()
        }
        val row = HeartbeatEntity(
            deviceId = "b".repeat(64), displayName = "", timestamp = 9_000, lat = 1.0, lng = 2.0, accuracy = 5f,
            battery = 80, motionState = "WALKING", expectedIntervalSeconds = 60, capturedAt = 4_000
        )
        // Dated by when the fix was taken, so the alert can say how old it is.
        assertEquals(
            ReportedFix(lat = 1.0, lng = 2.0, accuracy = 5f, capturedAtMs = 4_000), lastPosition { row }
        )
        assertEquals(null, lastPosition { null })
        assertEquals(null, lastPosition { throw IllegalStateException("database is locked") })
    }

    @Test fun `with sharing off an SOS reaches only the SOS contacts`() = assertEquals(
        mapOf(sosContact to SOS_ALERT),
        Phone(settings = AppSettings(heartbeatEnabled = false)).send(isSos = true, regularDuringSos = true).kinds()
    )
}

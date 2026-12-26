package com.locapeer.beacon

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.ReadingStatus
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.annotation.Config

/** Contacts still get a position that this phone could not store, on a full disk for example. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class HeartbeatSenderStorageTest {
    private val alex = "a".repeat(64)

    /** The kinds sent while every write to our own history fails. */
    private fun sentKinds(isSos: Boolean): List<Int> = runBlocking {
        val sent = mutableListOf<Int>()
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        HeartbeatSender(
            keyManager = mock(KeyManager::class.java, Answer { "1".repeat(64) to "b".repeat(64) }),
            crypto = CryptoUtils(),
            relayClient = mock(NostrRelayClient::class.java, Answer {
                when (it.method.name) {
                    "isOnline" -> true
                    "publishEvent" -> { sent += it.getArgument<NostrEvent>(0).kind; null }
                    else -> null
                }
            }),
            peerDao = mock(PeerDao::class.java, Answer { flowOf(listOf(peer)) }),
            sharingConfigDao = mock(PeerSharingConfigDao::class.java, Answer {
                listOf(PeerSharingConfig(peerDeviceId = alex, isSosContact = true))
            }),
            heartbeatDao = mock(HeartbeatDao::class.java, Answer { throw IllegalStateException("disk full") }),
            prefs = mock(AppPreferences::class.java, Answer { flowOf(AppSettings()) }),
            intervalManager = AdaptiveIntervalManager(LiveViewRegistry()),
        ).send(
            HeartbeatReading(
                lat = 1.0, lng = 1.0, accuracy = 5f, speed = 0f, bearing = 0f, altitude = 0.0,
                capturedAt = 1_000L, provider = "gps", fixAgeSeconds = 0L, stationary = false, hasFix = true,
                motionStateLabel = "WALKING", attemptTimeMs = System.currentTimeMillis(), captureOffsetMinutes = 0,
                battery = 80, isSos = isSos, cadencePulse = true, livePulse = false, liveViewers = emptySet(),
                verdict = QualityVerdict(ReadingStatus.ACCEPTED, null),
            ),
            awaitingFreshFix = { false }, tempShareRunning = { false }
        )
        sent
    }

    @Test fun `an SOS goes out`() = assertEquals(listOf(NostrEventKind.SOS_ALERT), sentKinds(isSos = true))

    @Test fun `a regular update goes out`() =
        assertEquals(listOf(NostrEventKind.HEARTBEAT), sentKinds(isSos = false))
}

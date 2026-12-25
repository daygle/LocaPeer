package com.locapeer.subscriber

import android.app.Application
import android.app.NotificationManager
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.notifications.NotificationHistory
import com.locapeer.settings.AppPreferences
import com.locapeer.supervised.ContactAddApprovalManager
import com.locapeer.supervised.EXTRA_REGISTER_REQUESTED_AT
import com.locapeer.supervised.SupervisedModeManager
import com.locapeer.supervised.SupervisedRegisterPayload
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.supervised.SupervisionInviteResponder
import com.locapeer.supervised.SupervisionResponseSender
import com.locapeer.util.AppNotifications
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The supervisor's Accept must answer the request the device is waiting on, not one it withdrew. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SupervisionRegisterRequestTest {
    private val alex = "a".repeat(64)
    private val app = RuntimeEnvironment.getApplication()
    private val tray = app.getSystemService(NotificationManager::class.java)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
    private val events = SupervisionEvents(
        context = app,
        keyManager = mock(KeyManager::class.java),
        peerDao = mock(PeerDao::class.java, Answer {
            PeerEntity(deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "", locationRole = "NONE")
        }),
        sharingConfigDao = mock(PeerSharingConfigDao::class.java),
        prefs = mock(AppPreferences::class.java),
        notificationManager = tray,
        supervisedModeManager = mock(SupervisedModeManager::class.java),
        supervisionApprovalManager = mock(SupervisionApprovalManager::class.java),
        contactAddApprovalManager = mock(ContactAddApprovalManager::class.java),
        supervisionResponseSender = mock(SupervisionResponseSender::class.java),
        supervisionInviteResponder = mock(SupervisionInviteResponder::class.java),
        notificationHistory = NotificationHistory(tray, db.notificationRecordDao()),
    )

    @Before fun channels() = AppNotifications.ensureChannels(app)

    @After fun close() = db.close()

    private val now = System.currentTimeMillis() / 1000

    private fun request(requestedAt: Long?) = runBlocking {
        events.processRegisterRequest(
            NostrEvent(
                id = "r$requestedAt", pubkey = alex, createdAt = now, kind = NostrEventKind.SUPERVISED_REGISTER,
                tags = emptyList(),
                content = Json.encodeToString(
                    SupervisedRegisterPayload(
                        devicePubkeyHex = alex, deviceName = "Alex", deviceRelayUrl = "", requestedAt = requestedAt
                    )
                )
            )
        )
    }

    /** The request times that Accept and Decline would answer. */
    private fun answers(): List<Long> = tray.activeNotifications.single().notification.actions.map {
        shadowOf(it.actionIntent).savedIntent.getLongExtra(EXTRA_REGISTER_REQUESTED_AT, -1)
    }

    @Test fun `a request made again replaces the one shown`() {
        request(now - 60)
        assertEquals(listOf(now - 60, now - 60), answers())
        request(now)
        assertEquals(listOf(now, now), answers())
    }

    @Test fun `an older request delivered late doesn't`() {
        request(now)
        request(now - 60)
        request(null)
        assertEquals(listOf(now, now), answers())
    }
}

package com.locapeer.subscriber

import android.app.NotificationManager
import android.content.Context
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.supervised.ContactAddApprovalManager
import com.locapeer.supervised.SupervisedInviteResponsePayload
import com.locapeer.supervised.SupervisedModeManager
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.supervised.SupervisionInviteResponder
import com.locapeer.supervised.SupervisionResponseSender
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer

/** A declined invite must switch supervision of that contact off again. */
class SupervisionInviteDeclineTest {
    private val alex = "a".repeat(64)

    private fun cleared(ownSupervisor: String = "", supervising: Boolean = true, accepted: Boolean = false): List<String> =
        runBlocking {
            val cleared = mutableListOf<String>()
            SupervisionEvents(
                context = mock(Context::class.java),
                keyManager = mock(KeyManager::class.java),
                peerDao = mock(PeerDao::class.java, Answer {
                    PeerEntity(deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "", locationRole = "NONE")
                }),
                sharingConfigDao = mock(PeerSharingConfigDao::class.java, Answer {
                    if (it.method.name == "clearSupervision") cleared += it.getArgument<String>(0)
                    if (it.method.name == "getForPeer") PeerSharingConfig(peerDeviceId = alex, isMySupervised = supervising)
                    else Unit
                }),
                prefs = mock(AppPreferences::class.java, Answer {
                    when (it.method.name) {
                        "getSettings" -> flowOf(AppSettings(supervisorPubkey = ownSupervisor))
                        "supervisionStartedAt" -> 0L
                        else -> Unit
                    }
                }),
                notificationManager = mock(NotificationManager::class.java),
                supervisedModeManager = mock(SupervisedModeManager::class.java),
                supervisionApprovalManager = mock(SupervisionApprovalManager::class.java),
                contactAddApprovalManager = mock(ContactAddApprovalManager::class.java),
                supervisionResponseSender = mock(SupervisionResponseSender::class.java),
                supervisionInviteResponder = mock(SupervisionInviteResponder::class.java),
                notificationHistory = mock(com.locapeer.notifications.NotificationHistory::class.java),
            ).processSupervisedInviteResponse(
                NostrEvent(
                    id = "d", pubkey = alex, createdAt = System.currentTimeMillis() / 1000,
                    kind = NostrEventKind.SUPERVISED_INVITE_RESPONSE, tags = emptyList(),
                    content = Json.encodeToString(SupervisedInviteResponsePayload(alex, accepted))
                )
            )
            cleared
        }

    @Test fun `a decline ends the supervision`() = assertEquals(listOf(alex), cleared())

    @Test fun `also when we are supervised ourselves`() =
        assertEquals(listOf(alex), cleared(ownSupervisor = "b".repeat(64)))

    @Test fun `an acceptance changes nothing`() = assertEquals(emptyList<String>(), cleared(accepted = true))

    @Test fun `a contact we don't supervise changes nothing`() =
        assertEquals(emptyList<String>(), cleared(supervising = false))
}

package com.locapeer.subscriber

import android.app.Application
import android.app.NotificationManager
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.supervised.ContactAddApprovalManager
import com.locapeer.supervised.SupervisedModeManager
import com.locapeer.supervised.SupervisedRegisterResponsePayload
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.supervised.SupervisionInviteResponder
import com.locapeer.supervised.SupervisionResponseSender
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The supervisor's answer to this device's request to be supervised. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SupervisionRegisterResponseTest {
    private val supervisor = "a".repeat(64)
    private val own = "b".repeat(64)

    /** The decisions applied for an answer of the [accepted] kind whose content says [inContent]. */
    private fun applied(accepted: Boolean, inContent: Boolean): List<Boolean> = runBlocking {
        val applied = mutableListOf<Boolean>()
        val now = System.currentTimeMillis() / 1000
        val settings = AppSettings(
            supervisorPubkey = supervisor, supervisedModeEnabled = true,
            supervisionPending = true, supervisionRequestedAt = now - 60
        )
        SupervisionEvents(
            context = RuntimeEnvironment.getApplication(),
            keyManager = mock(KeyManager::class.java, Answer { "" to own }),
            peerDao = mock(PeerDao::class.java),
            sharingConfigDao = mock(PeerSharingConfigDao::class.java),
            prefs = mock(AppPreferences::class.java, Answer {
                when (it.method.name) {
                    "getSettings" -> flowOf(settings)
                    "applySupervisionRegistrationResponse" -> true.also { _ -> applied += it.getArgument<Boolean>(2) }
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
        ).processRegisterResponse(
            NostrEvent(
                id = "r", pubkey = supervisor, createdAt = now,
                kind = if (accepted) NostrEventKind.SUPERVISED_REGISTER_ACCEPT else NostrEventKind.SUPERVISED_REGISTER_DECLINE,
                tags = emptyList(),
                content = Json.encodeToString(SupervisedRegisterResponsePayload(own, inContent, now - 60))
            ),
            accepted
        )
        applied
    }

    @Test fun `the supervisor's answer is applied`() {
        assertEquals(listOf(true), applied(accepted = true, inContent = true))
        assertEquals(listOf(false), applied(accepted = false, inContent = false))
    }

    @Test fun `an answer that contradicts itself is ignored`() {
        assertEquals(emptyList<Boolean>(), applied(accepted = true, inContent = false))
        assertEquals(emptyList<Boolean>(), applied(accepted = false, inContent = true))
    }
}

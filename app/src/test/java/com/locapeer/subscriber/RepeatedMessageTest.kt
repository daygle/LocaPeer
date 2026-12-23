package com.locapeer.subscriber

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.messaging.DeliveryAckPayload
import com.locapeer.messaging.MessageNotifier
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A message a relay delivers again is acknowledged again, in case the app stopped before it did. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class RepeatedMessageTest {
    private val sender = "a".repeat(64)
    private lateinit var db: AppDatabase
    private val published = mutableListOf<NostrEvent>()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private inline fun <reified T : Any> answering(vararg answers: Pair<String, (Array<Any?>) -> Any?>): T {
        val byName = answers.toMap()
        return mock(T::class.java, Answer { call ->
            byName[call.method.name]?.invoke(call.arguments) ?: Mockito.RETURNS_DEFAULTS.answer(call)
        })
    }

    private fun events() = MessageEvents(
        context = mock(Context::class.java),
        relayClient = answering<NostrRelayClient>("publishEvent" to { args ->
            published += args[0] as NostrEvent
            null
        }),
        keyManager = answering<KeyManager>("ensureKeypair" to { "00" to "11" }),
        crypto = answering<CryptoUtils>("sha256" to { byteArrayOf(0) }, "bytesToHex" to { "ack" }),
        messageDao = db.messageDao(),
        circleReceiptDao = db.circleReceiptDao(),
        messageReactionDao = db.messageReactionDao(),
        peerDao = db.peerDao(),
        circleDao = db.circleDao(),
        prefs = mock(AppPreferences::class.java),
        messageNotifier = mock(MessageNotifier::class.java),
        circleEvents = mock(CircleEvents::class.java),
    )

    /** Delivers a message that is stored already; returns the ids acknowledged for it. */
    private fun deliverAgain(
        contact: Boolean = true,
        messagingEnabled: Boolean = true,
        change: (MessageEntity) -> MessageEntity = { it },
    ): List<String> = runBlocking {
        if (contact) {
            db.peerDao().upsertPeer(
                PeerEntity(
                    deviceId = sender, displayName = "Alex", publicKeyHex = sender, relayUrl = "", locationRole = "NONE",
                    messagingEnabled = messagingEnabled
                )
            )
        }
        db.messageDao().insert(
            change(
                MessageEntity(
                    id = "m", peerId = sender, senderPublicKeyHex = sender, content = "hi", timestamp = 1L,
                    isMine = false, nostrEventId = "m"
                )
            )
        )
        events().processDmInBackground(
            NostrEvent(
                id = "m", pubkey = sender, createdAt = 1L, kind = NostrEventKind.ENCRYPTED_DM,
                tags = emptyList(), content = "hi"
            )
        )
        published.filter { it.kind == NostrEventKind.DELIVERY_ACK }
            .map { Json.decodeFromString<DeliveryAckPayload>(it.content).eventId }
    }

    @Test fun `an unread message is acknowledged again`() = assertEquals(listOf("m"), deliverAgain())

    @Test fun `a circle message is acknowledged again`() =
        assertEquals(listOf("m"), deliverAgain { it.copy(peerId = "g", groupId = "g") })

    @Test fun `a read message is not`() = assertEquals(emptyList<String>(), deliverAgain { it.copy(isRead = true) })

    @Test fun `a message hidden by a block is not`() =
        assertEquals(emptyList<String>(), deliverAgain { it.copy(isBlocked = true) })

    @Test fun `a blocked contact learns nothing`() =
        assertEquals(emptyList<String>(), deliverAgain(messagingEnabled = false))

    @Test fun `someone who is no longer a contact learns nothing`() =
        assertEquals(emptyList<String>(), deliverAgain(contact = false))

    @Test fun `only the author's own delivery counts`() =
        assertEquals(emptyList<String>(), deliverAgain { it.copy(senderPublicKeyHex = "b".repeat(64)) })
}

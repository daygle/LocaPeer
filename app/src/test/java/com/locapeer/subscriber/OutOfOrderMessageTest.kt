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
import com.locapeer.messaging.GroupMessage
import com.locapeer.messaging.GroupWire
import com.locapeer.messaging.MessageEditPayload
import com.locapeer.messaging.MessageNotifier
import com.locapeer.messaging.MessageReplyPayload
import com.locapeer.messaging.ReactionPayload
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Relays send stored events newest first, so an edit or reaction can arrive before its message. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class OutOfOrderMessageTest {
    private val me = "c".repeat(64)
    private val alex = "a".repeat(64)
    private val sam = "b".repeat(64)
    private val circle = "11111111-2222-3333-4444-555555555555"
    private val logicalId = "66666666-7777-8888-9999-000000000000"
    private lateinit var db: AppDatabase
    private lateinit var events: MessageEvents
    private var nextId = 0

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        events = newEvents()
        listOf(alex, sam).forEach {
            db.peerDao().upsertPeer(
                PeerEntity(deviceId = it, displayName = "Peer", publicKeyHex = it, relayUrl = "", locationRole = "NONE")
            )
        }
    }

    @After fun tearDown() = db.close()

    /** A fresh event handler over the same database, as after a process restart. */
    private fun newEvents() = MessageEvents(
        context = mock(Context::class.java),
        relayClient = mock(NostrRelayClient::class.java),
        keyManager = answering<KeyManager>("ensureKeypair" to { "00" to me }),
        crypto = answering<CryptoUtils>("sha256" to { byteArrayOf(0) }, "bytesToHex" to { "ack" }),
        messageDao = db.messageDao(),
        circleReceiptDao = db.circleReceiptDao(),
        messageReactionDao = db.messageReactionDao(),
        peerDao = db.peerDao(),
        circleDao = db.circleDao(),
        prefs = answering<AppPreferences>("getLeftCircles" to { flowOf(emptyMap<String, Any>()) }),
        messageNotifier = mock(MessageNotifier::class.java),
        circleEvents = answering<CircleEvents>("applyPendingDisband" to { false }),
    )

    private inline fun <reified T : Any> answering(vararg answers: Pair<String, (Array<Any?>) -> Any?>): T {
        val byName = answers.toMap()
        return mock(T::class.java, Answer { call ->
            byName[call.method.name]?.invoke(call.arguments) ?: Mockito.RETURNS_DEFAULTS.answer(call)
        })
    }

    private fun event(from: String, at: Long, kind: Int, content: String, id: String = "e${nextId++}") =
        NostrEvent(id = id, pubkey = from, createdAt = at, kind = kind, tags = emptyList(), content = content)

    private suspend fun message(at: Long = 100) =
        events.processDmInBackground(event(alex, at, NostrEventKind.ENCRYPTED_DM, "old", id = "m"))

    private suspend fun circleMessage() = events.processDmInBackground(
        event(
            alex, 100, NostrEventKind.ENCRYPTED_DM, id = "cm",
            content = GroupWire.encode(
                GroupMessage(circle, "Family", listOf(me, alex, sam), "old", creator = alex, mid = logicalId)
            )
        )
    )

    private suspend fun edit(text: String, at: Long, from: String = alex, target: String = "m", group: String? = null) =
        events.processMessageEdit(
            event(
                from, at, NostrEventKind.MESSAGE_EDIT,
                Json.encodeToString(MessageEditPayload(target, text, group, editedAt = at * 1000))
            )
        )

    private suspend fun react(
        emoji: String,
        at: Long,
        from: String = alex,
        target: String = "m",
        group: String? = null,
        reactedAt: Long? = null,
        handler: MessageEvents = events,
    ) = handler.processReaction(
        event(
            from, at, NostrEventKind.MESSAGE_REACTION,
            Json.encodeToString(ReactionPayload(target, emoji, group, reactedAt ?: 0L))
        )
    )

    private suspend fun stored(id: String = "m"): MessageEntity = checkNotNull(db.messageDao().getByNostrEventId(id))

    @Test fun `an edit that arrives before its message is applied`() = runBlocking {
        edit("new", at = 200)
        message()
        assertEquals("new", stored().content)
        assertEquals(200_000L, stored().editedAt)
    }

    @Test fun `the newest of several early edits wins`() = runBlocking {
        edit("newest", at = 300)
        edit("newer", at = 200)
        message()
        assertEquals("newest", stored().content)
    }

    @Test fun `someone else's early edit changes nothing`() = runBlocking {
        edit("forged", at = 200, from = sam)
        message()
        assertEquals("old", stored().content)
    }

    @Test fun `an early circle edit and reaction are applied`() = runBlocking {
        react("👍", at = 300, from = sam, target = logicalId, group = circle)
        edit("new", at = 200, target = logicalId, group = circle)
        edit("forged", at = 250, from = sam, target = logicalId, group = circle)
        circleMessage()
        assertEquals("new", stored("cm").content)
        assertEquals("👍", db.messageReactionDao().getEmoji("cm", sam))
    }

    @Test fun `an early reaction to their own message is applied`() = runBlocking {
        react("👍", at = 200)
        message()
        assertEquals("👍", stored().peerReaction)
    }

    @Test fun `an older reaction does not replace a newer one`() = runBlocking {
        message()
        react("❤️", at = 300)
        react("👍", at = 200)
        assertEquals("❤️", stored().peerReaction)
        react("😀", at = 400)
        assertEquals("😀", stored().peerReaction)
    }

    @Test fun `a reaction that was taken back stays gone`() = runBlocking {
        message()
        react("", at = 300)
        react("👍", at = 200)
        assertNull(stored().peerReaction)
    }

    @Test fun `an older circle reaction does not replace a newer one`() = runBlocking {
        circleMessage()
        react("❤️", at = 300, from = sam, target = logicalId, group = circle)
        react("👍", at = 200, from = sam, target = logicalId, group = circle)
        react("👍", at = 100, from = alex, target = logicalId, group = circle)
        assertEquals("❤️", db.messageReactionDao().getEmoji("cm", sam))
        // Each member's reactions are ordered on their own.
        assertEquals("👍", db.messageReactionDao().getEmoji("cm", alex))
    }

    @Test fun `reactions within one second are ordered by the sender milliseconds`() = runBlocking {
        message(at = 300)
        react("❤️", at = 300, reactedAt = 300_100L)
        react("👍", at = 300, reactedAt = 300_900L)
        assertEquals("👍", stored().peerReaction)
        react("😀", at = 300, reactedAt = 300_500L)
        assertEquals("👍", stored().peerReaction)
    }

    @Test fun `reaction order survives a restart for direct messages`() = runBlocking {
        message(at = 300)
        react("❤️", at = 300, reactedAt = 300_900L)
        val restarted = newEvents()
        react("👍", at = 300, reactedAt = 300_500L, handler = restarted)
        assertEquals("❤️", stored().peerReaction)
    }

    @Test fun `cleared reaction order survives a restart in a circle`() = runBlocking {
        circleMessage()
        react("", at = 300, from = sam, target = logicalId, group = circle, reactedAt = 300_900L)
        val restarted = newEvents()
        react("👍", at = 300, from = sam, target = logicalId, group = circle, reactedAt = 300_500L, handler = restarted)
        assertNull(db.messageReactionDao().getEmoji("cm", sam))
    }

    private val quoted = "1".repeat(64)
    private val reply = "2".repeat(64)

    private suspend fun direct(id: String, at: Long, from: String = alex) =
        events.processDmInBackground(event(from, at, NostrEventKind.ENCRYPTED_DM, "text", id = id))

    private suspend fun link(from: String = alex) = events.processMessageReply(
        event(from, 201, NostrEventKind.MESSAGE_REPLY, Json.encodeToString(MessageReplyPayload(reply, quoted)))
    )

    @Test fun `a reply shows its quote in whatever order the three events arrive`() = runBlocking {
        val steps = listOf<suspend () -> Unit>({ link() }, { direct(reply, 200) }, { direct(quoted, 100) })
        for (order in listOf("012", "021", "102", "120", "201", "210")) {
            order.forEach { steps[it.digitToInt()]() }
            assertEquals(order, quoted, stored(reply).replyToId)
            db.messageDao().deleteAll()
        }
    }

    @Test fun `only the author can link a reply, early or not`() = runBlocking {
        link(from = sam)
        direct(reply, 200)
        direct(quoted, 100)
        assertNull(stored(reply).replyToId)
    }

    private suspend fun circleReply(at: Long = 200) = events.processDmInBackground(
        event(
            sam, at, NostrEventKind.ENCRYPTED_DM, id = "cr",
            content = GroupWire.encode(
                GroupMessage(circle, "Family", listOf(me, alex, sam), "reply", creator = alex, mid = "other", rto = logicalId)
            )
        )
    )

    @Test fun `a circle reply shows its quote even if the quoted message arrives later`() = runBlocking {
        circleReply()
        // Until then it reads as a plain message, not as a reply to something deleted.
        assertNull(stored("cr").replyToId)
        circleMessage()
        assertEquals("cm", stored("cr").replyToId)
    }
}

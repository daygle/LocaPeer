package com.locapeer.nostr

import android.app.Application
import android.net.ConnectivityManager
import androidx.room.Room
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.dao.PeerDao
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Relay behavior exercised through a fake WebSocket. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class UnconfirmedEventTest {
    private val url = "wss://relay.example"
    private val crypto = CryptoUtils()
    private val me = newKeypair()
    private val contact = newKeypair()
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries().build()

    @After fun tearDown() = db.close()

    /** Private and public key, in hex. */
    private fun newKeypair(): Pair<String, String> = crypto.generatePrivateKey().let {
        crypto.bytesToHex(it) to crypto.bytesToHex(crypto.getXOnlyPublicKey(it))
    }

    /** A relay that takes every event and answers only when told to. */
    private class Relay : WebSocket.Factory {
        val eventIds = CopyOnWriteArrayList<String>()
        val requestIds = CopyOnWriteArrayList<String>()
        @Volatile var eventBytes = 0
        @Volatile var cancelled = false
        @Volatile var connections = 0
        private lateinit var socket: WebSocket
        private lateinit var listener: WebSocketListener

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            connections++
            this.listener = listener
            socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean {
                    val frame = Json.parseToJsonElement(text).jsonArray
                    when (frame[0].jsonPrimitive.content) {
                        "EVENT" -> {
                            eventBytes += text.length
                            eventIds += frame[1].jsonObject.getValue("id").jsonPrimitive.content
                        }
                        "REQ" -> requestIds += frame[1].jsonPrimitive.content
                    }
                    return true
                }
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() { cancelled = true }
            }
            return socket
        }

        fun open() = listener.onOpen(
            socket,
            Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1).code(101).message("").build(),
        )

        fun confirm(eventId: String) = listener.onMessage(socket, """["OK","$eventId",true,""]""")

        fun deliver(wrap: NostrEvent, wireId: String = "test") = listener.onMessage(
            socket,
            """["EVENT","$wireId",${Json.encodeToString(NostrEvent.serializer(), wrap)}]"""
        )

        /** Answers the last keep-alive probe. */
        fun answerProbe() = listener.onMessage(socket, """["EOSE","lp-keepalive"]""")

        fun endHistory(wireId: String, metadata: String) =
            listener.onMessage(socket, """["EOSE","$wireId",$metadata]""")

        /** Refuses a history request. */
        fun refuse(wireId: String) = listener.onMessage(socket, """["CLOSED","$wireId","error: busy"]""")

        /** The connection is lost. */
        fun drop() = listener.onFailure(socket, IOException("lost"), null)

        /** Part of a message arrives. */
        fun receive(bytes: Long) = checkNotNull(socket.request().tag(ReceivedBytes::class)).add(bytes)
    }

    /** A freshly started app, connected to [relay]. */
    private fun startApp(relay: Relay): NostrRelayClient {
        val keys = mock(KeyManager::class.java) { call -> if (call.method.name in setOf("loadedKeypair", "storedKeypair")) me else null }
        return NostrRelayClient(
            RuntimeEnvironment.getApplication(), db.pendingMessageDao(), mock(PeerDao::class.java),
            mock(AppPreferences::class.java), crypto, keys,
        ).also {
            it.sockets = { relay }
            it.connect()
            it.connect(url)
            relay.open()
        }
    }

    private suspend fun until(condition: suspend () -> Boolean) = withTimeout(10_000L) { while (!condition()) delay(10) }

    private suspend fun queued() = db.pendingMessageDao().getSendOrder(url, urgentPattern = "").size

    private fun event(kind: Int, content: String = "hello") =
        NostrEvent.rumor(me.second, kind, content, listOf(listOf("p", contact.second)), crypto)

    @Test fun `a failed incoming event can be replayed after retryInbound`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        app.subscribe(
            "test",
            NostrFilter(
                kinds = listOf(NostrEventKind.GIFT_WRAP, NostrEventKind.EPHEMERAL_GIFT_WRAP),
                pTags = listOf(me.second)
            )
        )
        val inner = NostrEvent.rumor(
            contact.second,
            NostrEventKind.ENCRYPTED_DM,
            "hello",
            listOf(listOf("p", me.second)),
            crypto,
        )
        val wrap = GiftWrap.wrap(inner, me.second, contact.first, crypto, ephemeral = false)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000L) { app.updates.filterIsInstance<RelayUpdate.Event>().first() }
        }
        relay.deliver(wrap)
        val update = first.await()
        assertEquals(inner, update.event)

        val before = relay.requestIds.size
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000L) { app.updates.filterIsInstance<RelayUpdate.Event>().first() }
        }
        app.retryInbound(update.event, update.wrapId)
        until { relay.requestIds.size > before }
        relay.deliver(wrap)
        assertEquals(inner, second.await().event)
    }

    @Test fun `a queue flush gets past events the relay never answers`() = runBlocking {
        repeat(OUTBOX_FLUSH_WINDOW + 2) {
            db.pendingMessageDao().insert(
                com.locapeer.data.entity.PendingMessageEntity(
                    relayUrl = url,
                    content = """["EVENT",${Json.encodeToString(NostrEvent.serializer(), event(NostrEventKind.ENCRYPTED_DM, "m$it"))}]"""
                )
            )
        }
        val relay = Relay()
        startApp(relay)
        until { relay.eventIds.size == OUTBOX_FLUSH_WINDOW }
        delay(200)
        assertEquals(OUTBOX_FLUSH_WINDOW, relay.eventIds.size)

        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        until { relay.eventIds.size == OUTBOX_FLUSH_WINDOW + 2 }
        assertEquals("unanswered events stay queued", OUTBOX_FLUSH_WINDOW + 2, queued())
    }

    @Test fun `an unanswered message is sent again on a connection that works, but not forever`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        until { relay.eventIds.size == 1 }
        relay.answerProbe()
        delay(200)
        assertEquals("it may still be answered", 1, relay.eventIds.size)

        repeat(MAX_UNANSWERED_RETRIES) { sent ->
            ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
            relay.answerProbe()
            until { relay.eventIds.size == sent + 2 }
        }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        relay.answerProbe()
        delay(200)
        assertEquals(1 + MAX_UNANSWERED_RETRIES, relay.eventIds.size)
        assertEquals("it stays queued for the next connection", 1, queued())

        // A flush for a newer message must not take the old one along.
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        until { relay.eventIds.size == 2 + MAX_UNANSWERED_RETRIES }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        relay.answerProbe()
        until { relay.eventIds.size == 3 + MAX_UNANSWERED_RETRIES }
        delay(200)
        assertEquals(3 + MAX_UNANSWERED_RETRIES, relay.eventIds.size)

        // The user asking for it sends both.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        app.flushAllPending()
        until { relay.eventIds.size == 5 + MAX_UNANSWERED_RETRIES }
    }

    @Test fun `a queueable event waits for the first relay target`() = runBlocking {
        val relay = Relay()
        val keys = mock(KeyManager::class.java) { call -> if (call.method.name in setOf("loadedKeypair", "storedKeypair")) me else null }
        val app = NostrRelayClient(
            RuntimeEnvironment.getApplication(), db.pendingMessageDao(), mock(PeerDao::class.java),
            mock(AppPreferences::class.java), crypto, keys,
        )
        app.sockets = { relay }
        app.connect()
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        delay(300)
        assertEquals(emptyList<String>(), relay.eventIds)

        app.connect(url)
        relay.open()
        until { relay.eventIds.isNotEmpty() }
    }

    @Test fun `a message is sent again by the next start, and forgotten once confirmed`() = runBlocking {
        val before = Relay()
        startApp(before).publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        until { before.eventIds.isNotEmpty() }
        assertEquals(1, queued())

        val after = Relay()
        val _ = startApp(after)
        until { after.eventIds.isNotEmpty() }
        after.confirm(after.eventIds.single())
        until { queued() == 0 }
    }

    @Test fun `silence for a long time does not count as delivered`() = runBlocking {
        val dead = Relay()
        val app = startApp(dead)
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        until { dead.eventIds.size == 1 }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        until { dead.eventIds.size == 2 }

        val working = Relay()
        val _ = startApp(working)
        until { working.eventIds.size == 2 }
    }

    @Test fun `a sent position is not stored`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        app.publishEvent(event(NostrEventKind.HEARTBEAT))
        // Events go out in order, so the position was dealt with once the message is out.
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM))
        until { relay.eventIds.size == 2 }
        assertEquals(1, queued())
    }

    @Test fun `EOSE with NIP-67 hints completes catch-up and a malformed cursor does not`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000L) { app.updates.filterIsInstance<RelayUpdate.CatchUpComplete>().first() }
        }
        val history = NostrFilter(historyPage = HistoryPage())
        app.subscribe("malformed", history)
        app.subscribe("finished", history)
        val (malformed, finished) = relay.requestIds

        // The inbound queue handles the malformed cursor before the finish hint.
        relay.endHistory(malformed, """{"before":5}""")
        relay.endHistory(finished, """["finish"]""")

        assertEquals(RelayUpdate.CatchUpComplete("finished"), completion.await())
    }

    @Test fun `a photo still on its way out keeps the socket until it had time to arrive`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM, content = "x".repeat(200_000)))
        until { relay.eventIds.isNotEmpty() }
        // At 2 KB/s the photo needs more than one keep-alive interval, but less than three.
        assertTrue("${relay.eventBytes} bytes", relay.eventBytes in 250_000..700_000)

        app.keepAliveTick()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        app.keepAliveTick()
        assertFalse(relay.cancelled)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(4))
        app.keepAliveTick()
        assertTrue(relay.cancelled)
    }

    @Test fun `a queue flush sends a photo again only once it had time to arrive`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM, content = "x".repeat(200_000)))
        until { relay.eventIds.size == 1 }

        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        app.flushAllPending()
        delay(500) // The flush runs in the background, and must not send anything.
        assertEquals(1, relay.eventIds.size)

        ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
        app.flushAllPending()
        until { relay.eventIds.size == 2 }
    }

    /** Connects a second relay, whose history ends first after [silence] from [relay]. Returns
     *  whether catch-up then waits for [relay], and completes after [finish], by default once
     *  [relay] is done too. */
    private suspend fun catchUpWaitsFor(
        relay: Relay, app: NostrRelayClient,
        finish: (other: Relay) -> Unit = { relay.endHistory(relay.requestIds.last(), """["finish"]""") },
        silence: suspend () -> Unit
    ): Boolean = coroutineScope {
        val other = Relay()
        app.sockets = { other }
        app.connect("wss://other.example")
        other.open()
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000L) { app.updates.filterIsInstance<RelayUpdate.CatchUpComplete>().first() }
        }
        app.subscribe("catch-up", NostrFilter(historyPage = HistoryPage()))
        silence()
        other.endHistory(other.requestIds.last(), """["finish"]""")
        val waited = withTimeoutOrNull(500L) { completion.join() } == null
        finish(other)
        assertEquals(RelayUpdate.CatchUpComplete("catch-up"), completion.await())
        waited
    }

    @Test fun `catch-up does not wait for a relay that sends nothing`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        assertFalse(catchUpWaitsFor(relay, app) { ShadowSystemClock.advanceBy(Duration.ofMinutes(2)) })
    }

    @Test fun `catch-up waits for a relay in the middle of a large message`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        assertTrue(catchUpWaitsFor(relay, app) {
            relay.receive(100_000)
            ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        })
    }

    @Test fun `catch-up waits for a relay whose request is behind a photo`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        app.publishEvent(event(NostrEventKind.ENCRYPTED_DM, content = "x".repeat(200_000)))
        until { relay.eventIds.isNotEmpty() }
        assertTrue(catchUpWaitsFor(relay, app) { ShadowSystemClock.advanceBy(Duration.ofMinutes(2)) })
    }

    /** [app]'s first relay connects again and sends all of its history. */
    private fun comeBack(app: NostrRelayClient) {
        val relay = Relay()
        app.sockets = { relay }
        app.connect(url)
        relay.open()
        relay.endHistory(relay.requestIds.last(), """["finish"]""")
    }

    @Test fun `catch-up waits for a relay that dropped in the middle of a large message`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        assertTrue(catchUpWaitsFor(relay, app, finish = { comeBack(app) }) {
            relay.receive(100_000)
            relay.drop()
        })
    }

    @Test fun `catch-up waits for a relay that dropped between two pages`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        assertTrue(catchUpWaitsFor(relay, app, finish = { comeBack(app) }) {
            val requests = relay.requestIds.size
            relay.endHistory(relay.requestIds.last(), """{"before":{"created_at":1000,"id":"${"a".repeat(64)}"}}""")
            until { relay.requestIds.size > requests }
            relay.drop()
        })
    }

    @Test fun `catch-up does not wait for a relay that dropped before sending anything`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        assertFalse(catchUpWaitsFor(relay, app, finish = {}) { relay.drop() })
    }

    @Test fun `catch-up stops waiting for a relay that does not come back`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        val giveUp = { other: Relay ->
            ShadowSystemClock.advanceBy(Duration.ofMinutes(15))
            // Anything that ends a request looks again.
            other.refuse(other.requestIds.last())
        }
        assertTrue(catchUpWaitsFor(relay, app, finish = giveUp) {
            relay.receive(100_000)
            relay.drop()
        })
    }

    @Test fun `a wake-up makes the reconnect that slept through its time`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        // Offline, it would wait for the network instead.
        val connectivity = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).networkCallbacks.forEach { it.onAvailable(checkNotNull(connectivity.activeNetwork)) }
        relay.drop()
        // The retry timer itself runs for at least four more seconds here.
        withTimeout(3_000L) {
            while (relay.connections < 2) {
                ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
                app.onDeviceAwake()
                delay(20)
            }
        }
    }

    @Test fun `a wake-up checks the connection, but not at every location`() = runBlocking {
        val relay = Relay()
        val app = startApp(relay)
        val before = relay.requestIds.size
        app.onDeviceAwake()
        delay(200)
        assertEquals(before, relay.requestIds.size)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        app.onDeviceAwake()
        until { relay.requestIds.size > before }
        // Nothing answers, so the next check gives the connection up.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        app.onDeviceAwake()
        until { relay.cancelled }
    }
}

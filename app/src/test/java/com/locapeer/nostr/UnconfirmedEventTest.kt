package com.locapeer.nostr

import android.app.Application
import androidx.room.Room
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.dao.PeerDao
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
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
        private lateinit var socket: WebSocket
        private lateinit var listener: WebSocketListener

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean {
                    val frame = Json.parseToJsonElement(text).jsonArray
                    when (frame[0].jsonPrimitive.content) {
                        "EVENT" -> eventIds += frame[1].jsonObject.getValue("id").jsonPrimitive.content
                        "REQ" -> requestIds += frame[1].jsonPrimitive.content
                    }
                    return true
                }
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
            }
            return socket
        }

        fun open() = listener.onOpen(
            socket,
            Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1).code(101).message("").build(),
        )

        fun confirm(eventId: String) = listener.onMessage(socket, """["OK","$eventId",true,""]""")

        fun endHistory(wireId: String, metadata: String) =
            listener.onMessage(socket, """["EOSE","$wireId",$metadata]""")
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

    private suspend fun queued() = db.pendingMessageDao().getIdsForRelay(url).size

    private fun event(kind: Int) =
        NostrEvent.rumor(me.second, kind, "hello", listOf(listOf("p", contact.second)), crypto)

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
}

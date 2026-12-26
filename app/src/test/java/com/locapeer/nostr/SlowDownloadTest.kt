package com.locapeer.nostr

import android.app.Application
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer

/** The keep-alive against a real socket, on which a message can arrive in parts. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SlowDownloadTest {
    private val url = "wss://relay.example"
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }

    @After fun tearDown() = server.close()

    private suspend fun until(condition: () -> Boolean) = withTimeout(10_000L) { while (!condition()) delay(10) }

    @Test fun `a relay is kept while a message is still arriving, and dropped once it goes silent`() = runBlocking {
        lateinit var socket: WebSocket
        val app = NostrRelayClient(
            RuntimeEnvironment.getApplication(), mock(PendingMessageDao::class.java), mock(PeerDao::class.java),
            mock(AppPreferences::class.java), CryptoUtils(), mock(KeyManager::class.java),
        )
        // The app's own client, only pointed at the local server and allowed to skip TLS.
        val client = (app.sockets() as OkHttpClient).newBuilder()
            .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)).build()
        app.sockets = {
            WebSocket.Factory { request, listener ->
                val local = request.newBuilder().url("http://127.0.0.1:${server.localPort}").build()
                client.newWebSocket(local, listener).also { socket = it }
            }
        }
        app.connect()
        app.connect(url)

        server.accept().use { relay ->
            val key = relay.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                .first { it.startsWith("Sec-WebSocket-Key: ") }.substringAfter(": ")
            val accept = "${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".encodeUtf8().sha1().base64()
            val output = relay.getOutputStream()
            fun send(bytes: ByteArray) {
                output.write(bytes)
                output.flush()
            }
            send(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
            )
            until { app.relayStatus.value[url] == true }
            fun received() = checkNotNull(socket.request().tag(ReceivedBytes::class)).total

            val message = """["NOTICE","${"x".repeat(100_000)}"]""".toByteArray()
            val half = message.size / 2
            app.keepAliveTick() // Sends the probe, which nothing answers.
            // One unmasked text frame, its length in the next eight bytes.
            send(byteArrayOf(0x81.toByte(), 127) + ByteBuffer.allocate(8).putLong(message.size.toLong()).array())
            send(message.copyOf(half))
            until { received() >= half }
            app.keepAliveTick()
            send(message.copyOfRange(half, message.size))
            // The rest only arrives if the last tick kept the socket.
            until { received() > message.size }

            until {
                app.keepAliveTick()
                app.relayStatus.value[url] == false
            }
        }
    }
}

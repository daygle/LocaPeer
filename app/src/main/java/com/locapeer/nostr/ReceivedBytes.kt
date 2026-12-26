package com.locapeer.nostr

import okhttp3.Interceptor
import okio.Buffer
import okio.ForwardingSource
import okio.Socket
import okio.Source
import java.util.concurrent.atomic.AtomicLong

/**
 * How many bytes one relay socket has received so far, part-received messages included. OkHttp
 * reports a message only once all of it is here, which on a very slow link can take minutes.
 *
 * Attach one to the WebSocket request as a tag; [interceptor] then keeps it up to date.
 */
internal class ReceivedBytes {
    private val count = AtomicLong()
    val total: Long get() = count.get()

    fun add(bytes: Long) {
        count.addAndGet(bytes)
    }

    companion object {
        /** Counts what a tagged request's WebSocket reads, after decryption. */
        val interceptor = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            val received = chain.request().tag(ReceivedBytes::class)
            val socket = response.socket
            if (received == null || socket == null) response
            else response.newBuilder().socket(CountingSocket(socket, received)).build()
        }
    }

    private class CountingSocket(delegate: Socket, received: ReceivedBytes) : Socket by delegate {
        override val source: Source = object : ForwardingSource(delegate.source) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, byteCount).also { if (it > 0) received.add(it) }
        }
    }
}

package com.locapeer.nostr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** An event queued while its relay is reconnecting must not miss the flush made on connecting. */
class QueueThenFlushTest {

    private val outbox = mutableListOf<String>()
    private val flushed = mutableListOf<List<String>>()
    private var connected = false

    private fun flush() {
        flushed.add(outbox.toList())
    }

    @Test
    fun `a relay that connects and flushes before the insert is flushed again`() = runBlocking {
        queueThenFlush(
            frames = listOf("a", "b"),
            queue = { frame ->
                if (!connected) {
                    // The socket opens now: its own flush finds an empty outbox.
                    connected = true
                    flush()
                }
                outbox.add(frame)
            },
            isConnected = { connected },
            flush = ::flush
        )

        assertEquals(listOf(emptyList(), listOf("a", "b")), flushed)
    }

    @Test
    fun `a relay that is still down is left for the flush made on connecting`() = runBlocking {
        queueThenFlush(listOf("a"), { outbox.add(it) }, { connected }, ::flush)

        assertEquals(listOf("a"), outbox)
        assertEquals(emptyList<List<String>>(), flushed)
    }
}

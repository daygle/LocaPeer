package com.locapeer.nostr

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer

class DurableRelayQueueTest {
    @Serializable
    data class Item(val to: String, val recordedAt: Long = 0)

    private var stored: String? = null
    private val sent = mutableListOf<String>()
    private var buildFails = false
    private var publishedFails = false
    private var handoffFails = false
    /** Runs while an event is being built, as a change from another coroutine would. */
    private var whileBuilding: suspend () -> Unit = {}

    private val relay = mock(NostrRelayClient::class.java, Answer { call ->
        when (call.method.name) {
            "publishEvent" -> {
                sent += (call.arguments[0] as NostrEvent).content
                null
            }
            // Internal Kotlin functions have a module-name suffix in their JVM name.
            else -> if (call.method.name.startsWith("awaitPublished")) {
                if (handoffFails) error("not stored") else null
            } else RETURNS_DEFAULTS.answer(call)
        }
    })

    private val queue = DurableRelayQueue(
        tag = "test",
        relayClient = relay,
        serializer = Item.serializer(),
        read = { stored },
        write = { stored = it },
        prune = { items, now -> items.unexpired(now, 60_000L, 2, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) } },
        onPublished = { if (publishedFails) error("later") },
        buildEvent = { item ->
            whileBuilding()
            if (buildFails) error("no key")
            NostrEvent("id", "me", 0L, 1, emptyList(), item.to, "")
        },
    )

    private fun item(to: String) = Item(to, System.currentTimeMillis())

    @Test fun `an item stays stored until it has been handed over`() = runBlocking {
        val item = item("a")
        queue.update { it + item }
        buildFails = true
        assertFalse(queue.deliver(item))
        assertTrue(stored!!.contains("\"a\""))
        buildFails = false
        queue.retryAll()
        assertEquals(listOf("a"), sent)
        assertNull(stored)
    }

    @Test fun `an item withdrawn while its event is built is not sent`() = runBlocking {
        val item = item("a")
        queue.update { it + item }
        whileBuilding = { queue.update { emptyList() } }
        assertFalse(queue.deliver(item))
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun `an item stays stored until the relay client has taken it`() = runBlocking {
        val item = item("a")
        queue.update { it + item }
        handoffFails = true
        assertFalse(queue.deliver(item))
        assertTrue(stored!!.contains("\"a\""))
        handoffFails = false
        queue.retryAll()
        assertNull(stored)
    }

    @Test fun `an item whose follow-up fails is kept for a retry`() = runBlocking {
        val item = item("a")
        queue.update { it + item }
        publishedFails = true
        assertFalse(queue.deliver(item))
        publishedFails = false
        queue.retryAll()
        assertNull(stored)
    }

    @Test fun `a refused item does not hold up the others`() = runBlocking {
        queue.update { it + item("a") + item("b") }
        queue.retryAll { it.to != "a" }
        assertEquals(listOf("b"), sent)
        assertTrue(stored!!.contains("\"a\""))
    }

    @Test fun `old items go, the newest are kept and one without a time is stamped`() {
        val now = 1_000_000L
        val items = listOf(Item("old", 1L), Item("x", now), Item("none", 0L), Item("y", now))
        assertEquals(
            listOf(Item("none", now), Item("y", now)),
            items.unexpired(now, 60_000L, 2, { it.recordedAt }) { it, at -> it.copy(recordedAt = at) }
        )
    }

    @Test fun `unreadable data counts as nothing owed`() = runBlocking {
        stored = "{broken"
        queue.retryAll()
        assertNull(stored)
        assertEquals(emptyList<String>(), sent)
    }
}

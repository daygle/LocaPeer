package com.locapeer.data

import android.app.Application
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.entity.PendingMessageEntity
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.flushPendingBatch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `PeerManager` empties the outbox of a removed contact with [PendingMessageDao.deleteForPubkey].
 * The stored row is the compact `["EVENT", ...]` JSON with no recipient column, so the match runs
 * on the `["p","<hex>"]` tag. These tests pin that it drops exactly the events addressed to that
 * key - also when the tag is upper case - keeps every other row, and keeps the removal and
 * deletion commands that tell the contact the relationship ended.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class PendingMessageOutboxTest {

    private val removed = "aa".repeat(32)
    private val other = "bb".repeat(32)

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun event(id: String, tags: String, kind: Int = NostrEventKind.ENCRYPTED_DM) =
        """["EVENT",{"id":"$id","pubkey":"${"cc".repeat(32)}","created_at":0,"kind":$kind,""" +
            """"tags":$tags,"content":"QUJD","sig":"00"}]"""

    private suspend fun queue(relayUrl: String, content: String) {
        db.pendingMessageDao().insert(PendingMessageEntity(relayUrl = relayUrl, content = content))
    }

    /** What `PeerManager.wipeAllPeerData` runs. */
    private suspend fun removeFromOutbox(pubkey: String) = db.pendingMessageDao().deleteForPubkey(
        pubkey = pubkey,
        keepPeerRemoved = PendingMessageDao.kindPattern(NostrEventKind.PEER_REMOVED),
        keepDeleteMessages = PendingMessageDao.kindPattern(NostrEventKind.DELETE_MY_MESSAGES),
        keepDeleteLocation = PendingMessageDao.kindPattern(NostrEventKind.DELETE_MY_LOCATION)
    )

    private suspend fun rows(relayUrl: String) = with(db.pendingMessageDao()) {
        getSendOrder(relayUrl, urgentPattern = "").mapNotNull { getById(it) }
    }

    private suspend fun queuedIds() =
        rows("wss://a") + rows("wss://b")

    private fun PendingMessageEntity.id() =
        content.substringAfter("\"id\":\"").substringBefore("\"")

    @Test
    fun `removing a contact drops only the events addressed to it`() = runBlocking {
        queue("wss://a", event("1", """[["p","$removed"]]"""))
        queue("wss://a", event("2", """[["p","$other"]]"""))
        queue("wss://b", event("3", """[["p","${removed.uppercase()}"]]"""))
        // No recipient: a broadcast heartbeat, which must survive a contact removal.
        queue("wss://b", """["EVENT",{"id":"4","kind":${NostrEventKind.HEARTBEAT},"tags":[],"content":"QUJD"}]""")

        removeFromOutbox(removed)

        assertEquals(listOf("2", "4"), queuedIds().map { it.id() })
    }

    @Test
    fun `an event that names several recipients goes when one of them is removed`() = runBlocking {
        queue("wss://a", event("1", """[["p","$other"],["p","$removed"]]"""))
        queue("wss://a", event("2", """[["p","$other"]]"""))

        removeFromOutbox(removed)

        val left = rows("wss://a")
        assertEquals(1, left.size)
        assertTrue(left.single().content.contains(other))
    }

    @Test
    fun `the notice that ends the relationship and the deletion requests stay queued`() = runBlocking {
        // A removal while the relay is down queues these three, then purges the rest.
        for ((index, kind) in listOf(
            NostrEventKind.PEER_REMOVED,
            NostrEventKind.DELETE_MY_MESSAGES,
            NostrEventKind.DELETE_MY_LOCATION
        ).withIndex()) {
            queue("wss://a", event("c$index", """[["p","$removed"]]""", kind))
        }
        queue("wss://a", event("m", """[["p","$removed"]]"""))

        removeFromOutbox(removed)

        assertEquals(listOf("c0", "c1", "c2"), queuedIds().map { it.id() })
    }

    @Test
    fun `the queue clean-up drops old and excess heartbeats and nothing else`() = runBlocking {
        val dao = db.pendingMessageDao()
        val pattern = PendingMessageDao.kindPattern(NostrEventKind.HEARTBEAT)
        val toOther = """[["p","$other"]]"""
        suspend fun queueAt(id: String, kind: Int, createdAt: Long) {
            // As long as a real key and id make it, so the kind sits where it does in the app.
            val content = event(id.padEnd(64, '0'), toOther, kind)
            val _ = dao.insert(PendingMessageEntity(relayUrl = "wss://a", content = content, createdAt = createdAt))
        }
        queueAt("old", NostrEventKind.HEARTBEAT, 1)
        queueAt("message", NostrEventKind.ENCRYPTED_DM, 1)
        for (id in listOf("first", "second", "third")) queueAt(id, NostrEventKind.HEARTBEAT, 10)

        dao.deleteStaleHeartbeats("wss://a", pattern, cutoff = 5)
        assertEquals(listOf("message", "first", "second", "third"), queuedIds().map { it.id().trimEnd('0') })

        dao.capHeartbeats("wss://a", pattern, keep = 2)
        assertEquals(listOf("message", "second", "third"), queuedIds().map { it.id().trimEnd('0') })
    }

    @Test
    fun `an SOS goes out before the backlog, the newest first`() = runBlocking {
        val dao = db.pendingMessageDao()
        val toOther = """[["p","$other"]]"""
        for ((id, kind) in listOf(
            "update" to NostrEventKind.HEARTBEAT, "sos1" to NostrEventKind.SOS_ALERT,
            "message" to NostrEventKind.ENCRYPTED_DM, "sos2" to NostrEventKind.SOS_ALERT
        )) queue("wss://a", event(id, toOther, kind))
        queue("wss://b", event("elsewhere", toOther, NostrEventKind.SOS_ALERT))

        val order = dao.getSendOrder("wss://a", PendingMessageDao.kindPattern(NostrEventKind.SOS_ALERT))
        assertEquals(listOf("sos2", "sos1", "update", "message"), order.mapNotNull { dao.getById(it) }.map { it.id() })
    }

    @Test
    fun `a flush skips a purged row and continues until a send fails`() = runBlocking {
        val dao = db.pendingMessageDao()
        queue("wss://a", event("removed", """[["p","$removed"]]"""))
        for (id in listOf("sent", "blocked", "waiting")) {
            queue("wss://a", event(id, """[["p","$other"]]"""))
        }
        val batch = dao.getSendOrder("wss://a", urgentPattern = "")
        removeFromOutbox(removed)

        val attempts = mutableListOf<String>()
        dao.flushPendingBatch(batch, Mutex(), isInFlight = { false }) { row ->
            val id = row.id()
            attempts += id
            id != "blocked"
        }

        assertEquals(listOf("sent", "blocked"), attempts)
    }

    @Test
    fun `a flush stops before the next row once the connection can take no more`() = runBlocking {
        val dao = db.pendingMessageDao()
        for (id in listOf("first", "second", "third")) {
            queue("wss://a", event(id, """[["p","$other"]]"""))
        }
        val batch = dao.getSendOrder("wss://a", urgentPattern = "")

        // The relay answered "rate-limited:" after the second send: the window check refuses.
        var windowOpen = 2
        val attempts = mutableListOf<String>()
        dao.flushPendingBatch(batch, Mutex(), isInFlight = { false }, beforeSend = { windowOpen-- > 0 }) { row ->
            attempts += row.id()
            true
        }

        assertEquals(listOf("first", "second"), attempts)
        assertEquals(3, rows("wss://a").size)
    }

    @Test
    fun `a flush skips a row that was sent while it waited for the lock`() = runBlocking {
        queue("wss://a", event("1", """[["p","$other"]]"""))
        // Not on its way when the flush looks first; sent by the time it holds the lock.
        val inFlight = ArrayDeque(listOf(false, true))
        val attempts = mutableListOf<String>()

        db.pendingMessageDao().flushPendingBatch(
            db.pendingMessageDao().getSendOrder("wss://a", urgentPattern = ""), Mutex(), isInFlight = { inFlight.removeFirst() }
        ) { row -> attempts.add(row.id()) }

        assertEquals(emptyList<String>(), attempts)
    }

    @Test
    fun `an unknown key leaves the whole outbox in place`() = runBlocking {
        queue("wss://a", event("1", """[["p","$other"]]"""))

        removeFromOutbox("dd".repeat(32))

        assertEquals(1, rows("wss://a").size)
    }

    @Test
    fun `events queued too long are dropped for every relay`() = runBlocking {
        val dao = db.pendingMessageDao()
        for ((id, relay, queuedAt) in listOf(
            Triple("old", "wss://a", 99L),
            Triple("oldToo", "wss://b", 1L),
            Triple("kept", "wss://b", 100L)
        )) {
            val content = event(id, """[["p","$other"]]""")
            dao.insert(PendingMessageEntity(relayUrl = relay, content = content, createdAt = queuedAt))
        }

        dao.deleteOlderThan(100L)

        assertEquals(listOf("kept"), queuedIds().map { it.id() })
    }

    @Test
    fun `the queue list reads only the start of a large event, with its kind`() = runBlocking {
        val large = event("f".repeat(64), """[["p","$other"]]""").replace("QUJD", "x".repeat(400_000))
        queue("wss://a", large)

        val listed = db.pendingMessageDao().getAll().first().single()

        assertEquals(400, listed.head.length)
        assertTrue(listed.head.contains("\"kind\":${NostrEventKind.ENCRYPTED_DM}"))
        assertEquals(large, db.pendingMessageDao().getById(listed.id)?.content)
    }
}

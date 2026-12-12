package com.locapeer.data

import android.app.Application
import androidx.room.Room
import com.locapeer.data.entity.PendingMessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * `PeerManager` empties the outbox of a removed contact with [PendingMessageDao.deleteForPubkey].
 * The stored row is the compact `["EVENT", ...]` JSON with no recipient column, so the match runs
 * on the `["p","<hex>"]` tag. These tests pin that it drops exactly the events addressed to that
 * key - also when the tag is upper case - and leaves every other row alone.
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

    private fun event(id: String, tags: String) =
        """["EVENT",{"id":"$id","pubkey":"${"cc".repeat(32)}","created_at":0,"kind":1060,""" +
            """"tags":$tags,"content":"QUJD","sig":"00"}]"""

    private suspend fun queue(relayUrl: String, content: String) {
        db.pendingMessageDao().insert(PendingMessageEntity(relayUrl = relayUrl, content = content))
    }

    @Test
    fun `removing a contact drops only the events addressed to it`() = runBlocking {
        queue("wss://a", event("1", """[["p","$removed"]]"""))
        queue("wss://a", event("2", """[["p","$other"]]"""))
        queue("wss://b", event("3", """[["p","${removed.uppercase()}"]]"""))
        // No recipient: a heartbeat broadcast, which must survive a contact removal.
        queue("wss://b", """["EVENT",{"id":"4","kind":1040,"tags":[],"content":"QUJD"}]""")

        db.pendingMessageDao().deleteForPubkey(removed)

        val left = db.pendingMessageDao().getForRelay("wss://a") + db.pendingMessageDao().getForRelay("wss://b")
        assertEquals(listOf("2", "4"), left.map { it.content.substringAfter("\"id\":\"").substringBefore("\"") })
    }

    @Test
    fun `an event that names several recipients goes when one of them is removed`() = runBlocking {
        queue("wss://a", event("1", """[["p","$other"],["p","$removed"]]"""))
        queue("wss://a", event("2", """[["p","$other"]]"""))

        db.pendingMessageDao().deleteForPubkey(removed)

        val left = db.pendingMessageDao().getForRelay("wss://a")
        assertEquals(1, left.size)
        assertTrue(left.single().content.contains(other))
    }

    @Test
    fun `an unknown key leaves the whole outbox in place`() = runBlocking {
        queue("wss://a", event("1", """[["p","$other"]]"""))

        db.pendingMessageDao().deleteForPubkey("dd".repeat(32))

        assertEquals(1, db.pendingMessageDao().getForRelay("wss://a").size)
    }
}

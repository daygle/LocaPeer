package com.locapeer.data

import android.app.Application
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.DeliveryState
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PendingMessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A message that no relay took is shown as failed, and only such a message can be retried. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class FailedMessageTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private suspend fun insert(id: String, state: DeliveryState, timestamp: Long = 0) = db.messageDao().insert(
        MessageEntity(
            id = id, peerId = "peer", senderPublicKeyHex = "me", content = "hi", timestamp = timestamp,
            isMine = true, deliveryState = state.name, nostrEventId = id
        )
    )

    private suspend fun state(id: String) = db.messageDao().getByNostrEventId(id)!!.deliveryState

    @Test fun `only an unsent message becomes failed, and a later acceptance clears it`() = runBlocking {
        insert("a", DeliveryState.SENDING)
        insert("b", DeliveryState.DELIVERED)
        db.messageDao().markFailedByNostrEventId("a")
        db.messageDao().markFailedByNostrEventId("b")
        assertEquals("FAILED", state("a"))
        assertEquals("DELIVERED", state("b"))
        db.messageDao().markSentByNostrEventId("a")
        assertEquals("SENT", state("a"))
    }

    @Test fun `messages the queue gave up on become failed`() = runBlocking {
        insert("old", DeliveryState.SENDING, timestamp = 1)
        insert("read", DeliveryState.READ, timestamp = 1)
        insert("new", DeliveryState.SENDING, timestamp = 10)
        db.messageDao().markFailedOlderThan(5)
        assertEquals(listOf("FAILED", "READ", "SENDING"), listOf(state("old"), state("read"), state("new")))
    }

    @Test fun `a message the app died on before queueing it becomes failed`() = runBlocking {
        val lost = "ab".repeat(32)
        val queued = "cd".repeat(32)
        val new = "ef".repeat(32)
        insert(lost, DeliveryState.SENDING, timestamp = 1)
        insert(queued, DeliveryState.SENDING, timestamp = 1)
        insert(new, DeliveryState.SENDING, timestamp = 10)
        db.pendingMessageDao().insert(PendingMessageEntity(relayUrl = "wss://a", content = """["EVENT",{"id":"$queued"}]"""))
        db.messageDao().markLostFailed(5)
        assertEquals(listOf("FAILED", "SENDING", "SENDING"), listOf(state(lost), state(queued), state(new)))
    }

    @Test fun `a failed message is retried once per tap`() = runBlocking {
        insert("a", DeliveryState.FAILED)
        assertEquals(1, db.messageDao().claimFailed("a"))
        assertEquals(0, db.messageDao().claimFailed("a"))
        db.messageDao().releaseFailed("a")
        assertEquals("FAILED", state("a"))
    }

    @Test fun `an event queued for another relay has not failed`() = runBlocking {
        val id = "ab".repeat(32)
        val frame = """["EVENT",{"id":"$id","content":"x"}]"""
        db.pendingMessageDao().insert(PendingMessageEntity(relayUrl = "wss://a", content = frame))
        assertFalse(db.pendingMessageDao().isQueuedElsewhere(id, "wss://a"))
        assertTrue(db.pendingMessageDao().isQueuedElsewhere(id, "wss://b"))
        assertFalse(db.pendingMessageDao().isQueuedElsewhere("cd".repeat(32), "wss://b"))
    }
}

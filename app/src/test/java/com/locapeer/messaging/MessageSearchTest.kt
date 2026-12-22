package com.locapeer.messaging

import android.app.Application
import androidx.room.Room
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MessageSearchTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private fun message(id: String, text: String, time: Long = 0, file: String? = null, blocked: Boolean = false, group: String? = null) =
        MessageEntity(
            id = id, peerId = group ?: "alice", senderPublicKeyHex = "alice", content = text, timestamp = time,
            isMine = false, mediaFilename = file, isBlocked = blocked, groupId = group
        )

    private suspend fun search(query: String): List<String> {
        val p = searchPatterns(query)
        return db.messageDao().searchMessages(p[0], p[1], p[2], p[3], 50).first().map { it.id }
    }

    @Test fun `every stored message is searched, newest first`() = runBlocking {
        db.messageDao().insert(message("old", "Dinner at six", time = 1))
        db.messageDao().insert(message("new", "after dinner", time = 2))
        db.messageDao().insert(message("file", "File", time = 3, file = "dinner-menu.pdf"))
        db.messageDao().insert(message("hidden", "dinner", time = 4, blocked = true))
        assertEquals(listOf("file", "new", "old"), search("DINNER"))
    }

    @Test fun `case is ignored beyond the Latin alphabet`() = runBlocking {
        db.messageDao().insert(message("a", "Привет, как дела"))
        assertEquals(listOf("a"), search("привет"))
        assertEquals(listOf("a"), search("ПРИВЕТ"))
    }

    @Test fun `wildcard characters are searched literally`() = runBlocking {
        db.messageDao().insert(message("a", "100% sure"))
        db.messageDao().insert(message("b", "100 people"))
        db.messageDao().insert(message("c", "a\\b"))
        assertEquals(listOf("a"), search("100%"))
        assertEquals(listOf("c"), search("a\\b"))
        assertTrue(search("_").isEmpty())
    }

    @Test fun `a hit names its conversation, and blocked or missing ones are left out`() {
        val alice = PeerEntity(
            deviceId = "alice", displayName = "Alice", publicKeyHex = "alice", relayUrl = "", locationRole = "NONE"
        )
        val found = listOf(message("a", "hi"), message("b", "hi", group = "g"), message("c", "hi", group = "gone"))
        val hits = messageHitsOf(found, listOf(alice), listOf(CircleEntity(id = "g", name = "Family")))
        assertEquals(listOf("Alice", "Family"), hits.map { it.conversationName })
        assertEquals(listOf("b"), messageHitsOf(found, listOf(alice.copy(messagingEnabled = false)),
            listOf(CircleEntity(id = "g", name = "Family"))).map { it.message.id })
    }

    @Test fun `a snippet starts near the match`() {
        assertEquals("short text", snippetAround("short\ntext", "text"))
        val snippet = snippetAround("x".repeat(200) + "needle", "NEEDLE")
        assertTrue(snippet.startsWith("…") && snippet.endsWith("needle") && snippet.length < 50)
    }

    @Test fun `a chat loads back to the found message`() = runBlocking {
        (1..5).forEach { db.messageDao().insert(message("m$it", "hi", time = it.toLong())) }
        assertEquals(4, db.messageDao().countBackTo("alice", "m2"))
        assertEquals(0, db.messageDao().countBackTo("alice", "deleted"))
    }

    @Test fun `only others' messages after the last one seen count as new`() {
        val list = listOf(message("a", ""), message("b", "").copy(isMine = true), message("c", ""))
        assertEquals(1, newSince(list, "a"))
        assertEquals(0, newSince(list, "c"))
        assertEquals(0, newSince(list, null))
    }
}

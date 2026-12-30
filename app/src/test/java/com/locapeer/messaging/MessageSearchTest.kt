package com.locapeer.messaging

import android.app.Application
import androidx.room.Room
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity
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

    private val alice = PeerEntity(
        deviceId = "alice", displayName = "Alice", publicKeyHex = "alice", relayUrl = "", locationRole = "NONE"
    )
    private val family = CircleEntity(id = "g", name = "Family")

    private suspend fun hits(query: String, peer: PeerEntity = alice) =
        findMessages(query, listOf(peer), listOf(family), db.messageDao()::getMatchingOlderThan)

    private suspend fun search(query: String) = hits(query).map { it.message.id }

    @Test fun `every stored message is searched, newest first`() = runBlocking {
        db.messageDao().insert(message("old", "Dinner at six", time = 1))
        db.messageDao().insert(message("new", "after dinner", time = 2))
        db.messageDao().insert(message("file", "File", time = 3, file = "dinner-menu.pdf"))
        db.messageDao().insert(message("hidden", "dinner", time = 4, blocked = true))
        assertEquals(listOf("file", "new", "old"), search("DINNER"))
    }

    @Test fun `case is ignored in every alphabet and position`() = runBlocking {
        db.messageDao().insert(message("a", "С Новым Годом!"))
        assertEquals(listOf("a"), search("новым годом"))
        assertEquals(listOf("a"), search("НОВЫМ"))
    }

    @Test fun `wildcard characters are searched literally`() = runBlocking {
        db.messageDao().insert(message("a", "100% sure"))
        db.messageDao().insert(message("b", "100 people"))
        assertEquals(listOf("a"), search("100%"))
        assertTrue(search("_").isEmpty())
    }

    @Test fun `many circle hits do not crowd out an older chat hit`() = runBlocking {
        db.messageDao().insert(message("chat", "hi", time = 0))
        // More than a page, all at one time, so paging must not skip or repeat any.
        repeat(SEARCH_PAGE_SIZE + 20) { db.messageDao().insert(message("c$it", "hi", time = 5, group = "g")) }
        val found = hits("hi")
        assertEquals(listOf("chat"), found.filter { it.section == HitSection.CHATS }.map { it.message.id })
        assertEquals(MAX_SEARCH_HITS, found.count { it.section == HitSection.CIRCLES })
        assertEquals(found.size, found.map { it.message.id }.toSet().size)
    }

    @Test fun `the search stops once every list that has conversations is full`() = runBlocking {
        repeat(SEARCH_PAGE_SIZE + 20) { db.messageDao().insert(message("m$it", "hi", time = it.toLong())) }
        suspend fun pages(circles: List<CircleEntity>): Int {
            var pages = 0
            findMessages("hi", listOf(alice), circles) { pattern, time, id, limit ->
                pages++
                db.messageDao().getMatchingOlderThan(pattern, time, id, limit)
            }
            return pages
        }
        assertEquals(1, pages(circles = emptyList()))
        // The circle's list could still fill up.
        assertEquals(2, pages(circles = listOf(family)))
    }

    @Test fun `a hit names its conversation, and blocked or missing ones are left out`() = runBlocking {
        db.messageDao().insert(message("a", "hi", time = 3))
        db.messageDao().insert(message("b", "hi", time = 2, group = "g"))
        db.messageDao().insert(message("c", "hi", time = 1, group = "gone"))
        assertEquals(listOf("Alice", "Family"), hits("hi").map { it.conversationName })
        assertEquals(listOf("b"), hits("hi", alice.copy(messagingEnabled = false)).map { it.message.id })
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

    @Test fun `the pattern fits whatever the search itself matches, in any case`() = runBlocking {
        // Every letter that Kotlin takes for an A-Z letter, such as the Turkish dotted capital I.
        val letters = (0x80..0xFFFF).map { it.toChar() }.filter { c -> ('a'..'z').any { it.equals(c, ignoreCase = true) } }
        assertTrue(letters.isNotEmpty())
        letters.forEachIndexed { i, c ->
            db.messageDao().insert(message("m$i", "x${c}y"))
            val plain = ('a'..'z').first { it.equals(c, ignoreCase = true) }
            assertTrue("$c", "m$i" in search("x${plain}y"))
        }
        db.messageDao().insert(message("emoji", "see 😀 \\o/ you"))
        assertEquals(listOf("emoji"), search("SEE 😀 \\O/"))
        assertTrue(search("q".repeat(60_000)).isEmpty())
        db.messageDao().insert(message("nul", "before\u0000after"))
        assertEquals(listOf("nul"), search("AFTER"))
        assertEquals(listOf("nul"), search("e\u0000a"))
    }
}

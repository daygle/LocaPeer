package com.locapeer.messaging

import android.app.Application
import androidx.room.Room
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.MessageType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ChatMediaCacheTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val cache = ChatMediaCache(db.messageDao(), maxChars = 1_000)

    @After fun tearDown() = db.close()

    private suspend fun photo(id: String) = db.messageDao().insert(
        MessageEntity(
            id = id, peerId = "alice", senderPublicKeyHex = "alice", content = "", timestamp = 1, isMine = false,
            contentType = MessageType.IMAGE, mediaBase64 = "bytes-$id"
        )
    )

    @Test fun `only the media of deleted messages is dropped`() = runBlocking {
        photo("a")
        photo("b")
        assertEquals("bytes-a", cache.load("a"))
        assertEquals("bytes-b", cache.load("b"))
        db.messageDao().deleteById("a")
        cache.dropDeleted()
        assertNull(cache.peek("a"))
        assertNull(cache.load("a"))
        assertEquals("bytes-b", cache.peek("b"))
    }

    @Test fun `every clean-up after a deletion tells the open chats`() = runBlocking {
        suspend fun firesOn(cleanUp: suspend () -> Unit) {
            val fired = async(start = CoroutineStart.UNDISPATCHED) { MediaCache.deletions.first() }
            cleanUp()
            withTimeout(5_000) { fired.await() }
        }
        firesOn { MediaCache.forgetDeletedMedia(app) }
        firesOn { MediaCache.clearDecryptedMedia(app) }
    }
}

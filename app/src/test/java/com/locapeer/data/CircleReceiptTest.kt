package com.locapeer.data

import android.app.Application
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.CircleReceiptEntity
import com.locapeer.data.entity.DeliveryState
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PendingMessageEntity
import com.locapeer.data.entity.overallState
import com.locapeer.di.DatabaseModule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A circle message shows its least advanced copy, and only the member a copy went to can move it. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class CircleReceiptTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        runBlocking {
            db.messageDao().insert(
                MessageEntity(
                    id = "m", peerId = "g", groupId = "g", senderPublicKeyHex = "me", content = "hi", timestamp = 1,
                    isMine = true, deliveryState = DeliveryState.SENDING.name
                )
            )
            db.circleReceiptDao().insertAll(
                listOf(
                    CircleReceiptEntity("e1", "m", "alice", queuedAt = 1),
                    CircleReceiptEntity("e2", "m", "bob", queuedAt = 1)
                )
            )
        }
    }

    @After fun tearDown() = db.close()

    private suspend fun state() = db.messageDao().getMatchingOlderThan("%", Long.MAX_VALUE, "", 1).single().deliveryState

    @Test fun `a copy that was never queued fails the message`() = runBlocking {
        val dao = db.circleReceiptDao()
        db.pendingMessageDao().insert(PendingMessageEntity(relayUrl = "wss://a", content = """["EVENT",{"id":"e1"}]"""))
        dao.markLostFailed(before = 1)
        assertEquals("SENDING", state())
        dao.markLostFailed(before = 5)
        assertEquals("FAILED", state())
        assertEquals(listOf("e2"), dao.getForMessage("m").filter { it.state == "FAILED" }.map { it.eventId })
    }

    @Test fun `the message follows its least advanced copy`() = runBlocking {
        val dao = db.circleReceiptDao()
        dao.markSent("e1")
        assertEquals("SENDING", state())
        dao.markSent("e2")
        assertEquals("SENT", state())
        dao.markRead("e1", "alice")
        assertEquals("SENT", state())
        dao.markDelivered("e2", "bob")
        assertEquals("DELIVERED", state())
        dao.markRead("e2", "bob")
        assertEquals("READ", state())
        // A late ack must not take it back.
        dao.markDelivered("e2", "bob")
        assertEquals("READ", state())
    }

    @Test fun `one failed copy shows until it is sent`() = runBlocking {
        val dao = db.circleReceiptDao()
        dao.markSent("e1")
        dao.markFailed("e1")
        assertEquals("SENDING", state())
        dao.markFailed("e2")
        assertEquals("FAILED", state())
        dao.markSent("e2")
        assertEquals("SENT", state())
    }

    @Test fun `a member cannot confirm another member's copy`() = runBlocking {
        db.circleReceiptDao().markRead("e1", "bob")
        db.circleReceiptDao().markDelivered("e1", "bob")
        assertEquals(setOf("SENDING"), db.circleReceiptDao().getForMessage("m").map { it.state }.toSet())
    }

    @Test fun `copies the queue gave up on fail, and receipts go with their message`() = runBlocking {
        db.circleReceiptDao().markFailedOlderThan(1)
        assertEquals("SENDING", state())
        db.circleReceiptDao().markFailedOlderThan(2)
        assertEquals("FAILED", state())
        db.messageDao().deleteById("m")
        db.messageReactionDao().deleteOrphans()
        assertEquals(emptyList<CircleReceiptEntity>(), db.circleReceiptDao().getForMessage("m"))
    }

    @Test fun `a retry keeps the failure of a member it is not sent to`() = runBlocking {
        val dao = db.circleReceiptDao()
        dao.markFailed("e1")
        dao.markFailed("e2")
        dao.replaceFailed("m", listOf(CircleReceiptEntity("e3", "m", "bob")))
        dao.markRead("e3", "bob")
        assertEquals(mapOf("e1" to "FAILED", "e3" to "READ"), dao.getForMessage("m").associate { it.eventId to it.state })
        assertEquals("FAILED", state())
    }

    @Test fun `a retry of an old message gets the full time to be sent`() = runBlocking {
        val dao = db.circleReceiptDao()
        dao.markRead("e1", "alice")
        dao.markFailed("e2")
        dao.replaceFailed("m", listOf(CircleReceiptEntity("e3", "m", "bob", queuedAt = 100)))
        // The outbox gave up on everything before 50. The message is older, this copy is not.
        dao.markFailedOlderThan(50)
        db.messageDao().markFailedOlderThan(50)
        assertEquals("SENDING", state())
        dao.markFailedOlderThan(101)
        assertEquals("FAILED", state())
    }

    @Test fun `a copy that never reached someone who left no longer counts`() = runBlocking {
        val dao = db.circleReceiptDao()
        db.circleDao().createCircle(CircleEntity(id = "g", name = "Family"), listOf("ALICE", "bob"))
        dao.markRead("e1", "alice")
        dao.markFailed("e2")
        suspend fun counted() = dao.observeForCircle("g").first()
        assertEquals("FAILED", counted().overallState())
        db.circleDao().removeMember("g", "bob")
        assertEquals(listOf("e1"), counted().map { it.eventId })
        assertEquals("READ", counted().overallState())
        // What did arrive stays, also after its member left.
        db.circleDao().clearMembers("g")
        assertEquals("READ", counted().overallState())
        assertEquals(null, emptyList<CircleReceiptEntity>().overallState())
    }

    @Test fun `a state this version does not know counts as read, in the chat and in the database`() = runBlocking {
        val unknown = CircleReceiptEntity("e1", "m", "alice", state = "SEEN_BY_WATCH")
        assertEquals("READ", listOf(unknown).overallState())
        assertEquals("SENT", listOf(unknown, unknown.copy(eventId = "e2", state = "SENT")).overallState())
        val dao = db.circleReceiptDao()
        dao.markRead("e2", "bob")
        db.openHelper.writableDatabase.execSQL("UPDATE circle_receipts SET state = 'SEEN_BY_WATCH' WHERE eventId = 'e1'")
        dao.updateMessage("m")
        assertEquals("READ", state())
    }

    @Test fun `the migration creates the table the exported schema declares`() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication()).name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(26) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val old = helper.writableDatabase
        DatabaseModule.ALL_MIGRATIONS.single { it.startVersion == 26 && it.endVersion == 27 }.migrate(old)
        val created = buildList {
            old.query("SELECT sql FROM sqlite_master WHERE tbl_name = 'circle_receipts' AND sql IS NOT NULL").use {
                while (it.moveToNext()) add(it.getString(0))
            }
        }
        val path = "com.locapeer.data.AppDatabase/27.json"
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)).bufferedReader().use { it.readText() }
        val entity = Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
            .getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "circle_receipts" }
        val expected = (listOf(entity) + entity.getValue("indices").jsonArray.map { it.jsonObject }).map {
            it.getValue("createSql").jsonPrimitive.content
                .replace("\${TABLE_NAME}", "circle_receipts").replace("IF NOT EXISTS ", "")
        }
        assertEquals(expected.toSet(), created.toSet())
        old.close()
    }

    @Test fun `a sent circle message is stored with its copies or not at all`() = runBlocking {
        val message = db.messageDao().getMatchingOlderThan("%", Long.MAX_VALUE, "", 1).single().copy(id = "n")
        db.circleReceiptDao().insertMessageWithCopies(message, listOf(CircleReceiptEntity("e3", "n", "alice", queuedAt = 1)))
        assertEquals(listOf("e3"), db.circleReceiptDao().getForMessage("n").map { it.eventId })

        db.openHelper.writableDatabase.execSQL("DROP TABLE circle_receipts")
        val failed = runCatching {
            db.circleReceiptDao().insertMessageWithCopies(
                message.copy(id = "o"), listOf(CircleReceiptEntity("e4", "o", "alice", queuedAt = 1))
            )
        }.isFailure
        assertEquals(true, failed)
        assertEquals(setOf("m", "n"), db.messageDao().getMatchingOlderThan("%", Long.MAX_VALUE, "", 9).map { it.id }.toSet())
    }
}

package com.locapeer.data

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.di.DatabaseModule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the registered v24 -> v25 migration (quoted replies and edits) against the exported schemas. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class ReplyEditMigrationTest {

    private var database: SupportSQLiteDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun migrationAddsTheColumnsTheExportedSchemaDeclares() {
        val db = migratedDatabase()
        val before = messagesColumns(schema(24))
        val expected = messagesColumns(schema(25))
        assertEquals(setOf("replyToId", "editedAt"), expected - before)
        assertEquals(expected, messagesColumns(db))
    }

    @Test
    fun existingMessagesKeepTheirContentAndStartUnrepliedAndUnedited() {
        val db = migratedDatabase { old ->
            old.execSQL(
                """
                INSERT INTO messages (id, peerId, groupId, isRead, isMine, isBlocked,
                    senderPublicKeyHex, content, timestamp, deliveryState, nostrEventId,
                    nostrEventIdsByMember, contentType)
                VALUES ('1','a',NULL,0,0,0,'a','hello',1,'DELIVERED','','','TEXT')
                """.trimIndent()
            )
        }
        db.query("SELECT content, replyToId, editedAt FROM messages WHERE id = '1'").use {
            assertTrue(it.moveToFirst())
            assertEquals("hello", it.getString(0))
            assertTrue(it.isNull(1))
            assertTrue(it.isNull(2))
        }
    }

    private fun migratedDatabase(seed: (SupportSQLiteDatabase) -> Unit = {}): SupportSQLiteDatabase {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
                // A null name keeps the database in memory, so tests cannot collide.
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(24) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (entity in schema(24).getValue("entities").jsonArray.map { it.jsonObject }) {
                            val table = entity.getValue("tableName").jsonPrimitive.content
                            db.execSQL(entity.createSql(table))
                            for (index in entity["indices"]?.jsonArray.orEmpty()) {
                                db.execSQL(index.jsonObject.createSql(table))
                            }
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        val db = helper.writableDatabase
        database = db
        seed(db)
        // The registered migration, so a bump that forgets ALL_MIGRATIONS fails this test.
        DatabaseModule.ALL_MIGRATIONS
            .single { it.startVersion == 24 && it.endVersion == 25 }
            .migrate(db)
        return db
    }

    /** `${TABLE_NAME}` is Room's placeholder for the table the statement belongs to. */
    private fun JsonObject.createSql(table: String): String =
        getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)

    private fun messagesColumns(schema: JsonObject): Set<String> =
        schema.getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "messages" }
            .getValue("fields").jsonArray
            .map { it.jsonObject.getValue("columnName").jsonPrimitive.content }
            .toSet()

    private fun messagesColumns(db: SupportSQLiteDatabase): Set<String> {
        val columns = mutableSetOf<String>()
        db.query("PRAGMA table_info(`messages`)").use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) columns += cursor.getString(name)
        }
        return columns
    }

    private fun schema(version: Int): JsonObject {
        val path = "com.locapeer.data.AppDatabase/$version.json"
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) {
            "$path is not on the unit-test classpath; see app/build.gradle.kts (test resources)"
        }.bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
    }
}

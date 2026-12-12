package com.locapeer.data

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.dao.PER_GROUP_UNREAD_COUNT_SQL
import com.locapeer.data.dao.PER_PEER_UNREAD_COUNT_SQL
import com.locapeer.di.DatabaseModule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the registered migration against the exported v22 schema and the actual DAO SQL. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class UnreadIndexMigrationTest {

    private var database: SupportSQLiteDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun migrationProducesTheMessagesIndicesTheExportedSchemaDeclares() {
        val db = migratedDatabase()

        val before = messagesIndices(schema(22))
        val expected = messagesIndices(schema(23))
        val actual = messagesIndices(db)

        assertEquals(setOf(UNREAD_INDEX), expected.keys - before.keys)
        assertEquals(expected, actual)
        assertEquals(before, actual - UNREAD_INDEX)
    }

    @Test
    fun bothUnreadQueriesUseTheCoveringIndexWithoutSorting() {
        val db = migratedDatabase()
        for (sql in listOf(PER_PEER_UNREAD_COUNT_SQL, PER_GROUP_UNREAD_COUNT_SQL)) {
            val plan = queryPlan(db, sql)
            assertTrue(plan, plan.contains("USING COVERING INDEX $UNREAD_INDEX"))
            assertFalse(plan, plan.contains("TEMP B-TREE"))
        }
    }

    @Test
    fun migrationPreservesMessagesAndSeparatesCircleAndDirectCounts() {
        val db = migratedDatabase { old ->
            old.execSQL(
                """
                INSERT INTO messages (id, peerId, groupId, isRead, isMine, isBlocked,
                    senderPublicKeyHex, content, timestamp, deliveryState, nostrEventId,
                    nostrEventIdsByMember, contentType, mediaBase64)
                VALUES
                    ('1','a',NULL,0,0,0,'a','photo',1,'DELIVERED','','','IMAGE','YWJj'),
                    ('2','a',NULL,1,0,0,'a','read',2,'DELIVERED','','','TEXT',NULL),
                    ('3','a',NULL,0,1,0,'me','sent',3,'SENT','','','TEXT',NULL),
                    ('4','b',NULL,0,0,1,'b','blocked',4,'DELIVERED','','','TEXT',NULL),
                    ('5','c','c',0,0,0,'a','one',5,'DELIVERED','','','TEXT',NULL),
                    ('6','c','c',0,0,0,'b','two',6,'DELIVERED','','','TEXT',NULL)
                """.trimIndent()
            )
        }
        db.query("SELECT count(*), max(mediaBase64) FROM messages").use {
            assertTrue(it.moveToFirst())
            assertEquals(6, it.getInt(0))
            assertEquals("YWJj", it.getString(1))
        }
        fun counts(sql: String) = db.query(sql).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(0), cursor.getInt(1))
            }
        }
        assertEquals(mapOf("a" to 1), counts(PER_PEER_UNREAD_COUNT_SQL))
        assertEquals(mapOf("c" to 2), counts(PER_GROUP_UNREAD_COUNT_SQL))
    }

    private fun migratedDatabase(seed: (SupportSQLiteDatabase) -> Unit = {}): SupportSQLiteDatabase {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
                // A null name keeps the database in memory, so tests cannot collide.
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(22) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (entity in schema(22).getValue("entities").jsonArray.map { it.jsonObject }) {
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
        // The registered migration, so a v23 bump that forgets ALL_MIGRATIONS fails this test.
        DatabaseModule.ALL_MIGRATIONS
            .single { it.startVersion == 22 && it.endVersion == 23 }
            .migrate(db)
        return db
    }

    /** `${TABLE_NAME}` is Room's placeholder for the table the statement belongs to. */
    private fun JsonObject.createSql(table: String): String =
        getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)

    /** Index name -> column names, from an exported schema. */
    private fun messagesIndices(schema: JsonObject): Map<String, List<String>> =
        messagesEntity(schema).getValue("indices").jsonArray.associate { index ->
            index.jsonObject.getValue("name").jsonPrimitive.content to index.jsonObject.columnNames()
        }

    /** The same map, read back from SQLite: what the migration actually left behind. */
    private fun messagesIndices(db: SupportSQLiteDatabase): Map<String, List<String>> {
        val indices = sortedMapOf<String, List<String>>()
        val names = mutableListOf<String>()
        db.query("PRAGMA index_list(`messages`)").use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) names += cursor.getString(name)
        }
        for (index in names) {
            // A primary key's own index is not part of the schema's index list.
            if (index.startsWith("sqlite_")) continue
            val columns = mutableListOf<String>()
            db.query("PRAGMA index_info(`$index`)").use { info ->
                val column = info.getColumnIndexOrThrow("name")
                while (info.moveToNext()) columns += info.getString(column)
            }
            indices[index] = columns
        }
        return indices
    }

    private fun JsonObject.columnNames(): List<String> =
        getValue("columnNames").jsonArray.map { it.jsonPrimitive.content }

    private fun messagesEntity(schema: JsonObject): JsonObject =
        schema.getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "messages" }

    private fun queryPlan(db: SupportSQLiteDatabase, sql: String): String {
        val steps = mutableListOf<String>()
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            val detail = cursor.getColumnIndexOrThrow("detail")
            while (cursor.moveToNext()) steps += cursor.getString(detail)
        }
        return steps.joinToString("; ")
    }

    private fun schema(version: Int): JsonObject {
        val path = "com.locapeer.data.AppDatabase/$version.json"
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) {
            "$path is not on the unit-test classpath; see app/build.gradle.kts (test resources)"
        }.bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
    }

    private companion object {
        const val UNREAD_INDEX = "index_messages_isRead_isMine_groupId_isBlocked_peerId"
    }
}

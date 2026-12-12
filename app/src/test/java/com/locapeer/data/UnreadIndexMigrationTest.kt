package com.locapeer.data

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.di.DatabaseModule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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

/**
 * v22 -> v23 adds two `messages` indices for the unread-count queries. That migration can fail in
 * two ways, and both stay quiet until the next launch:
 *
 *  - it creates an index Room does not declare (or misses one it does), so Room's schema
 *    validation throws "Migration didn't properly handle" when the app opens the database;
 *  - it creates the declared index, but SQLite does not pick it for the unread queries, so the
 *    counts keep scanning the whole table - inline media included - on every message write.
 *
 * These tests run the real migration on the real v22 schema, taken from the exported schema JSON,
 * then compare the resulting `messages` indices with the exported v23 schema and ask SQLite how it
 * would run each unread query. The instrumented [MigrationTest.migrate22To23] checks the same
 * migration through Room's own validation on a device; these run in `testDebugUnitTest`.
 */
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

        // v22 + exactly the two unread indices = what v23 declares = what the migration created.
        assertEquals(UNREAD_INDICES, expected.keys - before.keys)
        assertEquals(expected, actual)
        assertEquals(before - UNREAD_INDICES, actual - UNREAD_INDICES)
    }

    @Test
    fun unreadQueriesReadTheNewIndicesWithoutASortOrTempTable() {
        val db = migratedDatabase()

        val perPeer = queryPlan(db, PER_PEER_UNREAD_COUNT_SQL)
        assertTrue(
            "per-peer unread count did not use $PER_PEER_UNREAD_INDEX: $perPeer",
            perPeer.contains(PER_PEER_UNREAD_INDEX)
        )
        assertFalse(
            "per-peer unread count still groups or sorts in a temp b-tree: $perPeer",
            perPeer.contains("TEMP B-TREE")
        )

        val perGroup = queryPlan(db, PER_GROUP_UNREAD_COUNT_SQL)
        assertTrue(
            "per-group unread count did not use $PER_GROUP_UNREAD_INDEX: $perGroup",
            perGroup.contains(PER_GROUP_UNREAD_INDEX)
        )
        assertFalse(
            "per-group unread count still groups or sorts in a temp b-tree: $perGroup",
            perGroup.contains("TEMP B-TREE")
        )
    }

    /**
     * An in-memory database holding the schema an installed v22 build has - every entity and index
     * `createSql` from schemas/.../22.json - with the 22 -> 23 migration applied.
     */
    private fun migratedDatabase(): SupportSQLiteDatabase {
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
        /** The index names Room derives from MessageEntity.indices. */
        const val PER_PEER_UNREAD_INDEX = "index_messages_isRead_isMine_isBlocked_peerId"
        const val PER_GROUP_UNREAD_INDEX = "index_messages_isRead_isMine_groupId"
        val UNREAD_INDICES = setOf(PER_PEER_UNREAD_INDEX, PER_GROUP_UNREAD_INDEX)

        // The queries MessageDao.getUnreadCountsPerPeer / getUnreadCountsPerGroup compile to.
        // Keep them in sync with MessageDao: the point is SQLite's plan for these statements.
        const val PER_PEER_UNREAD_COUNT_SQL =
            "SELECT peerId, COUNT(*) as cnt FROM messages WHERE isRead = 0 AND isMine = 0 " +
                "AND isBlocked = 0 AND groupId IS NULL GROUP BY peerId"
        const val PER_GROUP_UNREAD_COUNT_SQL =
            "SELECT groupId AS peerId, COUNT(*) as cnt FROM messages WHERE groupId IS NOT NULL " +
                "AND isRead = 0 AND isMine = 0 GROUP BY groupId"
    }
}

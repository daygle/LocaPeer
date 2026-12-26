package com.locapeer.data

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.dao.LATEST_HEARTBEAT_PER_DEVICE_SQL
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

/**
 * Exercise the registered 23 -> 24 migration against the exported v23 schema, and check that the
 * query it was written for actually uses the new index.
 *
 * The latest-per-contact query used to read every stored heartbeat row (and every row's page) on
 * every ping, because `status` was in no index. The migration adds
 * `(status, deviceId, timestamp)`, which lets SQLite seek on the status and then walk each device's
 * timestamps in order, so MAX(timestamp) per device comes from the index alone.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class HeartbeatLatestIndexMigrationTest {

    private var database: SupportSQLiteDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun migrationProducesTheHeartbeatIndicesTheExportedSchemaDeclares() {
        val db = migratedDatabase()

        val before = heartbeatIndices(schema(23))
        val expected = heartbeatIndices(schema(24))
        val actual = heartbeatIndices(db)

        assertEquals(setOf(LATEST_INDEX), expected.keys - before.keys)
        assertEquals(expected, actual)
        assertEquals(before, actual - LATEST_INDEX)
    }

    @Test
    fun theLatestReadingQueryUsesTheNewIndexWithoutSorting() {
        val db = migratedDatabase()
        val plan = queryPlan(db, LATEST_HEARTBEAT_PER_DEVICE_SQL)
        assertTrue(plan, plan.contains("USING COVERING INDEX $LATEST_INDEX"))
        assertFalse(plan, plan.contains("TEMP B-TREE"))
        // Neither the index nor the table may be read from end to end: one seek per device.
        assertTrue(plan, plan.contains("deviceId>?") && plan.contains("deviceId=?"))
        assertFalse(plan, plan.contains("SCAN heartbeats"))
    }

    @Test
    fun migrationPreservesRowsAndTheQueryStillPicksTheNewestAcceptedReading() {
        val db = migratedDatabase { old ->
            // For device "a" the newest row is rejected: the query must return the accepted row
            // at 20, not the rejected attempt at 30.
            old.execSQL(
                """
                INSERT INTO heartbeats (id, deviceId, displayName, timestamp, lat, lng, accuracy,
                    battery, motionState, isSos, receivedAt, pinColor, speed, bearing, altitude,
                    expectedIntervalSeconds, capturedAt, capturedAtOffsetMinutes, source,
                    fixAgeSeconds, status, rejectReason)
                VALUES
                    (1,'a','Ada',10,1.0,1.0,5.0,80,'WALKING',0,10,'',1.0,0.0,10.0,300,10,0,'gps',0,'accepted',NULL),
                    (2,'a','Ada',20,2.0,2.0,5.0,80,'WALKING',0,20,'',1.0,0.0,10.0,300,20,0,'gps',0,'accepted',NULL),
                    (3,'a','Ada',30,3.0,3.0,900.0,80,'WALKING',0,30,'',1.0,0.0,10.0,300,30,0,'gps',0,'rejected','too_imprecise'),
                    (4,'b','Bob',15,4.0,4.0,5.0,50,'STATIONARY',0,15,'',0.0,0.0,10.0,900,15,0,'gps',0,'accepted',NULL),
                    (5,'a','Ada',20,4.0,4.0,5.0,80,'WALKING',0,31,'',1.0,0.0,10.0,300,20,0,'gps',0,'accepted',NULL),
                    (6,'a','Ada',20,5.0,5.0,900.0,80,'WALKING',0,32,'',1.0,0.0,10.0,300,20,0,'gps',0,'rejected','too_imprecise')
                """.trimIndent()
            )
        }

        db.query("SELECT COUNT(*) FROM heartbeats").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(6, cursor.getInt(0))
        }

        val latest = mutableMapOf<String, Long>()
        db.query(LATEST_HEARTBEAT_PER_DEVICE_SQL).use { cursor ->
            val device = cursor.getColumnIndexOrThrow("deviceId")
            val timestamp = cursor.getColumnIndexOrThrow("timestamp")
            val id = cursor.getColumnIndexOrThrow("id")
            val status = cursor.getColumnIndexOrThrow("status")
            assertEquals(2, cursor.count)
            while (cursor.moveToNext()) {
                assertEquals("accepted", cursor.getString(status))
                if (cursor.getString(device) == "a") assertEquals(5L, cursor.getLong(id))
                latest[cursor.getString(device)] = cursor.getLong(timestamp)
            }
        }
        assertEquals(mapOf("a" to 20L, "b" to 15L), latest)
    }

    private fun migratedDatabase(seed: (SupportSQLiteDatabase) -> Unit = {}): SupportSQLiteDatabase {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
                // A null name keeps the database in memory, so tests cannot collide.
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(23) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (entity in schema(23).getValue("entities").jsonArray.map { it.jsonObject }) {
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
        // The registered migration, so a v24 bump that forgets ALL_MIGRATIONS fails this test.
        DatabaseModule.ALL_MIGRATIONS
            .single { it.startVersion == 23 && it.endVersion == 24 }
            .migrate(db)
        return db
    }

    /** `${TABLE_NAME}` is Room's placeholder for the table the statement belongs to. */
    private fun JsonObject.createSql(table: String): String =
        getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)

    /** Index name -> column names, from an exported schema. */
    private fun heartbeatIndices(schema: JsonObject): Map<String, List<String>> =
        heartbeatsEntity(schema).getValue("indices").jsonArray.associate { index ->
            index.jsonObject.getValue("name").jsonPrimitive.content to index.jsonObject.columnNames()
        }

    /** The same map, read back from SQLite: what the migration actually left behind. */
    private fun heartbeatIndices(db: SupportSQLiteDatabase): Map<String, List<String>> {
        val indices = sortedMapOf<String, List<String>>()
        val names = mutableListOf<String>()
        db.query("PRAGMA index_list(`heartbeats`)").use { cursor ->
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

    private fun heartbeatsEntity(schema: JsonObject): JsonObject =
        schema.getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "heartbeats" }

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
        const val LATEST_INDEX = "index_heartbeats_status_deviceId_timestamp"
    }
}

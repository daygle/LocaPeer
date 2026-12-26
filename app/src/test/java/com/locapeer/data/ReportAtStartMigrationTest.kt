package com.locapeer.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.GeofenceAssignmentEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.di.DatabaseModule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v30 adds `reportAtStart` to geofence and proximity alerts, off for the ones already there. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class ReportAtStartMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val tables = listOf("geofence_assignments", "proximity_alerts")

    @Test fun `alerts survive with the switch off and the tables version 30 declares`() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(29) {
                    override fun onCreate(db: SupportSQLiteDatabase) = tables.forEach {
                        db.execSQL(table(29, it).getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", it))
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val db = helper.writableDatabase
        db.execSQL("PRAGMA foreign_keys = OFF")
        db.execSQL(
            "INSERT INTO geofence_assignments (id, geofenceId, trackedDeviceId, triggerOn, active, scheduleRules, createdAt) " +
                "VALUES ('a', 'g', 'p', 'ENTER', 1, '[]', 1)"
        )
        db.execSQL("INSERT INTO proximity_alerts (peerDeviceId, radiusMetres, active, scheduleRules) VALUES ('p', 500, 1, '[]')")
        DatabaseModule.ALL_MIGRATIONS.single { it.startVersion == 29 && it.endVersion == 30 }.migrate(db)
        tables.forEach { name ->
            db.query("SELECT active, reportAtStart FROM $name").use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
                assertEquals(0, it.getInt(1))
            }
            val actual = mutableMapOf<String, Pair<String, Boolean>>()
            db.query("PRAGMA table_info($name)").use {
                while (it.moveToNext()) {
                    actual[it.getString(it.getColumnIndexOrThrow("name"))] =
                        it.getString(it.getColumnIndexOrThrow("type")) to (it.getInt(it.getColumnIndexOrThrow("notnull")) == 1)
                }
            }
            val declared = table(30, name).getValue("fields").jsonArray.map { it.jsonObject }.associate {
                it.getValue("columnName").jsonPrimitive.content to
                    (it.getValue("affinity").jsonPrimitive.content to (it["notNull"]?.jsonPrimitive?.content == "true"))
            }
            assertEquals(declared, actual)
        }
        db.close()
    }

    @Test fun `the switch reaches the engine and the alert list`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.geofenceDao().upsert(GeofenceEntity("g", "Home", 0.0, 0.0, 150))
        val dao = db.geofenceAssignmentDao()
        for (on in listOf(true, false)) {
            dao.upsert(GeofenceAssignmentEntity("a", "g", "p", "ENTER", reportAtStart = on))
            assertEquals(on, dao.getActiveGeofencesForDevice("p").single().reportAtStart)
            assertEquals(on, dao.observeAll().first().single().reportAtStart)
        }
        db.close()
    }

    private fun table(version: Int, name: String): JsonObject {
        val path = "com.locapeer.data.AppDatabase/$version.json"
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)).bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
            .getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == name }
    }
}

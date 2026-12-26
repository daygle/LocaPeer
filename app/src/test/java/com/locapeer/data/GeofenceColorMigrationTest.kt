package com.locapeer.data

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.di.DatabaseModule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v31 adds `color` to geofence areas; the ones already there keep the purple they were drawn in. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class GeofenceColorMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun `areas survive unchanged and purple, in the table version 31 declares`() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(30) {
                    override fun onCreate(db: SupportSQLiteDatabase) = db.execSQL(
                        table(30, "geofences").getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", "geofences")
                    )
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val db = helper.writableDatabase
        db.execSQL(
            "INSERT INTO geofences (id, name, lat, lng, radiusMetres, createdAt, polygon) VALUES " +
                "('a', 'Home', 51.5, -0.1, 150, 7, NULL), ('b', 'Park', 1.0, 2.0, 900, 8, '0.0,0.0;0.0,0.01;0.01,0.01')"
        )
        val before = rows(db, OLD_COLUMNS)
        DatabaseModule.ALL_MIGRATIONS.single { it.startVersion == 30 && it.endVersion == 31 }.migrate(db)
        assertEquals(before.map { it + "PURPLE" }, rows(db, "$OLD_COLUMNS, color"))

        // name to (type, not null, default): Room refuses to open a table that differs from these.
        val actual = mutableMapOf<String, Triple<String, Boolean, String?>>()
        db.query("PRAGMA table_info(geofences)").use {
            while (it.moveToNext()) {
                actual[it.getString(it.getColumnIndexOrThrow("name"))] = Triple(
                    it.getString(it.getColumnIndexOrThrow("type")),
                    it.getInt(it.getColumnIndexOrThrow("notnull")) == 1,
                    it.getString(it.getColumnIndexOrThrow("dflt_value"))
                )
            }
        }
        val declared = table(31, "geofences").getValue("fields").jsonArray.map { it.jsonObject }.associate {
            it.getValue("columnName").jsonPrimitive.content to Triple(
                it.getValue("affinity").jsonPrimitive.content,
                it["notNull"]?.jsonPrimitive?.content == "true",
                it["defaultValue"]?.jsonPrimitive?.content
            )
        }
        assertEquals(declared, actual)
        db.close()
    }

    private fun rows(db: SupportSQLiteDatabase, columns: String): List<List<String?>> =
        db.query("SELECT $columns FROM geofences ORDER BY id").use {
            buildList { while (it.moveToNext()) add((0 until it.columnCount).map(it::getString)) }
        }

    private fun table(version: Int, name: String): JsonObject {
        val path = "com.locapeer.data.AppDatabase/$version.json"
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)).bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
            .getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == name }
    }

    private companion object {
        const val OLD_COLUMNS = "id, name, lat, lng, radiusMetres, createdAt, polygon"
    }
}

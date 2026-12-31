package com.locapeer.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.di.DatabaseModule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The device tests cover every version; these run with the unit tests. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class ReactionOrderMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The whole chain an old install walks, from the earliest schema kept. */
    @Test fun `a version 2 database opens in this version`() = opensInThisVersion(
        2, "INSERT INTO geofences (id, name, lat, lng, radiusMetres, trackedDeviceId, triggerOn, active, createdAt) " +
            "VALUES ('g', 'Home', 1.0, 2.0, 150, 'peer', 'BOTH', 1, 3)"
    )

    /** v33 adds `reaction_orders`. */
    @Test fun `a version 32 database opens in this version with its data`() = opensInThisVersion(
        32, "INSERT INTO geofences (id, name, lat, lng, radiusMetres, createdAt) VALUES ('g', 'Home', 1.0, 2.0, 150, 3)"
    )

    private fun opensInThisVersion(from: Int, insertHome: String) {
        val schema = checkNotNull(javaClass.classLoader?.getResourceAsStream("com.locapeer.data.AppDatabase/$from.json"))
            .bufferedReader().use { Json.parseToJsonElement(it.readText()) }.jsonObject.getValue("database").jsonObject
        val name = "migration-$from-33"
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(from) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { entity ->
                            val table = entity.getValue("tableName").jsonPrimitive.content
                            (listOf(entity) + entity["indices"]?.jsonArray.orEmpty().map { it.jsonObject }).forEach {
                                db.execSQL(it.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                            }
                        }
                        schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        ).use {
            it.writableDatabase.execSQL(insertHome)
        }
        // Room checks every table against this version's entities when it opens the file.
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*DatabaseModule.ALL_MIGRATIONS).build()
        try {
            assertEquals(33, db.openHelper.writableDatabase.version)
            db.openHelper.writableDatabase.query("SELECT name FROM geofences").use {
                it.moveToFirst()
                assertEquals("Home", it.getString(0))
            }
        } finally {
            db.close()
        }
    }
}

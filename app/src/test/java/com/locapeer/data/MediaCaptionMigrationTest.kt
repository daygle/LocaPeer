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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** v28 adds the caption to messages, and keeps the messages already there. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class MediaCaptionMigrationTest {
    @Test fun `messages survive and gain exactly the columns version 28 declares`() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication()).name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(27) {
                    override fun onCreate(db: SupportSQLiteDatabase) = db.execSQL(
                        messages(27).getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", "messages")
                    )
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val db = helper.writableDatabase
        db.execSQL(
            "INSERT INTO messages (id, peerId, senderPublicKeyHex, content, timestamp, isMine, deliveryState, " +
                "isRead, nostrEventId, nostrEventIdsByMember, isBlocked, contentType) " +
                "VALUES ('m', 'p', 'p', 'Photo', 1, 0, 'DELIVERED', 0, 'm', '', 0, 'IMAGE')"
        )
        DatabaseModule.ALL_MIGRATIONS.single { it.startVersion == 27 && it.endVersion == 28 }.migrate(db)
        db.query("SELECT content, mediaCaption FROM messages").use {
            assertTrue(it.moveToFirst())
            assertEquals("Photo", it.getString(0))
            assertTrue(it.isNull(1))
        }
        val actual = mutableMapOf<String, Pair<String, Boolean>>()
        db.query("PRAGMA table_info(messages)").use {
            while (it.moveToNext()) {
                actual[it.getString(it.getColumnIndexOrThrow("name"))] =
                    it.getString(it.getColumnIndexOrThrow("type")) to (it.getInt(it.getColumnIndexOrThrow("notnull")) == 1)
            }
        }
        val declared = messages(28).getValue("fields").jsonArray.map { it.jsonObject }.associate {
            it.getValue("columnName").jsonPrimitive.content to
                (it.getValue("affinity").jsonPrimitive.content to (it["notNull"]?.jsonPrimitive?.content == "true"))
        }
        assertEquals(declared, actual)
        db.close()
    }

    private fun messages(version: Int): JsonObject {
        val path = "com.locapeer.data.AppDatabase/$version.json"
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)).bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
            .getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "messages" }
    }
}

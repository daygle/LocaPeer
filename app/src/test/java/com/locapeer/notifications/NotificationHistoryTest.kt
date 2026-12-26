package com.locapeer.notifications

import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.R
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.NotificationRecordEntity
import com.locapeer.di.DatabaseModule
import com.locapeer.util.AppNotifications
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class NotificationHistoryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val tray = app.getSystemService(NotificationManager::class.java)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
    private val dao = db.notificationRecordDao()
    private val history = NotificationHistory(tray, dao)

    @After fun close() = db.close()

    private fun notification(title: String, at: Long) = NotificationCompat.Builder(app, AppNotifications.CHANNEL_ALERTS)
        .setSmallIcon(R.drawable.ic_notif_location)
        .setContentTitle(title).setContentText("500 m from you").setWhen(at).build()

    private fun record(title: String, at: Long, contact: String? = null) =
        NotificationRecordEntity(shownAt = at, title = title, text = "", contactId = contact)

    private suspend fun titles() = dao.observeAll().first().map { it.title }

    @Test fun `a posted notification is shown and remembered with its time`() = runBlocking {
        history.post("alex", 7, notification("Alex is nearby", at = 1234L), contactId = "alex")
        assertNotNull(shadowOf(tray).getNotification("alex", 7))
        val saved = withTimeout(5_000) { dao.observeAll().first { it.isNotEmpty() } }.single()
        assertEquals(record("Alex is nearby", 1234L, "alex").copy(id = saved.id, text = "500 m from you"), saved)
    }

    @Test fun `newest first and only the newest are kept`() = runBlocking {
        listOf(2L, 3L, 1L).forEach { dao.add(record("at $it", it), keep = 2) }
        assertEquals(listOf("at 3", "at 2"), titles())
    }

    @Test fun `a contact's records go with them and nobody else's`() = runBlocking {
        dao.insert(record("old", 1L, "alex"))
        dao.insert(record("new", 5L, "alex"))
        dao.insert(record("other", 1L, "sam"))
        dao.insert(record("nobody", 1L))
        dao.deleteForContact("alex", before = 5L)
        assertEquals(setOf("new", "other", "nobody"), titles().toSet())
        dao.deleteForContact("alex")
        assertEquals(setOf("other", "nobody"), titles().toSet())
    }

    @Test fun `one is deleted by itself`() = runBlocking {
        dao.insert(record("a", 2L))
        dao.insert(record("b", 1L))
        dao.delete(dao.observeAll().first().first { it.title == "a" }.id)
        assertEquals(listOf("b"), titles())
    }

    @Test fun `kept for 30 days or a shorter location history`() {
        val day = 86_400_000L
        assertEquals(70 * day, NotificationHistory.cutoff(100 * day, locationDays = 0))
        assertEquals(70 * day, NotificationHistory.cutoff(100 * day, locationDays = 90))
        assertEquals(93 * day, NotificationHistory.cutoff(100 * day, locationDays = 7))
    }

    @Test fun `the migration makes exactly the table version 29 declares`() {
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream("com.locapeer.data.AppDatabase/29.json"))
            .bufferedReader().use { it.readText() }
        val declared = Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
            .getValue("entities").jsonArray.map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "notification_history" }
        fun sql(value: String) = value.replace("\${TABLE_NAME}", "notification_history")
        val expected = listOf(sql(declared.getValue("createSql").jsonPrimitive.content)) +
            declared.getValue("indices").jsonArray.map { sql(it.jsonObject.getValue("createSql").jsonPrimitive.content) }
        val run = mutableListOf<String>()
        val recorder = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL") run += args[0] as String
            null
        } as androidx.sqlite.db.SupportSQLiteDatabase
        DatabaseModule.ALL_MIGRATIONS.single { it.startVersion == 28 && it.endVersion == 29 }.migrate(recorder)
        assertEquals(expected, run)
    }
}

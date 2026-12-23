package com.locapeer.data

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.GeofenceAssignmentEntity
import com.locapeer.data.entity.GeofenceEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DeferredOpenHelperTest {
    private val app = RuntimeEnvironment.getApplication()
    private var prepared = 0
    private var preparedOnMain = false
    private var failures = 0

    private fun database() = Room.databaseBuilder(app, AppDatabase::class.java, "deferred-test.db")
        .openHelperFactory(DeferredOpenHelperFactory {
            prepared++
            preparedOnMain = Looper.getMainLooper().isCurrentThread
            if (failures-- > 0) error("not yet")
            FrameworkSQLiteOpenHelperFactory()
        })
        .build()

    private fun area(id: String) = GeofenceEntity(id, "Area $id", 1.0, 2.0, 100)

    @Test fun `the database is prepared once, on first use and off the main thread`() {
        val db = database()
        assertEquals(0, prepared)
        runBlocking {
            db.geofenceDao().upsertAll(listOf(area("a"), area("b")))
            assertEquals(listOf("a", "b"), db.geofenceDao().getAllGeofences().first().map { it.id })
        }
        assertEquals(1, prepared)
        assertFalse(preparedOnMain)
        db.close()
        // What was written is in the file, not only in this connection.
        val again = database()
        runBlocking { assertEquals(2, again.geofenceDao().getAllIds().size) }
        again.close()
    }

    @Test fun `a failed preparation is tried again on the next use`() {
        failures = 1
        val db = database()
        runBlocking {
            assertTrue(runCatching { db.geofenceDao().getAllIds() }.isFailure)
            assertEquals(emptyList<String>(), db.geofenceDao().getAllIds())
        }
        assertEquals(2, prepared)
        db.close()
    }

    @Test fun `a database closed before its first use is never prepared`() {
        val db = database()
        db.close()
        runBlocking { assertTrue(runCatching { db.geofenceDao().getAllIds() }.isFailure) }
        assertEquals(0, prepared)
    }

    @Test fun `deleting an area removes only what uses it`() {
        val db = database()
        runBlocking {
            db.geofenceDao().upsertAll(listOf(area("a"), area("b")))
            for (id in listOf("a", "b")) {
                db.geofenceAssignmentDao().upsert(
                    GeofenceAssignmentEntity(id = "x$id", geofenceId = id, trackedDeviceId = "p", triggerOn = "ENTER")
                )
                db.geofenceAnnouncementDao().upsertAll(listOf(GeofenceAnnouncementEntity(id, "p", "ENTER", "[]")))
            }
            db.geofenceDao().deleteWithUses(area("a"))
            assertEquals(listOf("b"), db.geofenceDao().getAllIds())
            assertEquals(listOf("b"), db.geofenceAssignmentDao().observeAll().first().map { it.geofenceId })
            assertEquals(listOf("b"), db.geofenceAnnouncementDao().observeAll().first().map { it.geofenceId })
        }
        db.close()
    }
}

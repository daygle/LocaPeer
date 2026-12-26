package com.locapeer.geofence

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.AppDatabase
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class ImportAreasTest {
    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java
    ).build()

    private val vm: GeofenceViewModel = run {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings()))
        GeofenceViewModel(db.geofenceDao(), db.geofenceAssignmentDao(), db.geofenceAnnouncementDao(), db.peerDao(), prefs)
    }

    @After
    fun tearDown() = db.close()

    private fun import(areas: List<GeofenceExchange.ImportedArea>): Int? {
        val results = mutableListOf<Int?>()
        vm.importAreas(areas) { results += it }
        val deadline = System.currentTimeMillis() + 10_000
        while (results.isEmpty() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(results.isNotEmpty())
        return results.single()
    }

    @Test
    fun `importing the app's own export again adds nothing`() {
        val circle = GeofenceExchange.ImportedArea("Home", 51.501234567, -0.12, 250, null)
        val polygon = GeofenceExchange.ImportedArea("Park", 0.005, 0.005, 786, "0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0")
        assertEquals(2, import(listOf(circle, polygon)))

        val stored = runBlocking { db.geofenceDao().getAllGeofences().first() }
        assertEquals(0, import(GeofenceExchange.parse(GeofenceExchange.exportGeoJson(stored)).areas))
        assertEquals(0, import(GeofenceExchange.parse(GeofenceExchange.exportKml(stored)).areas))
        // The same place under another name, or the name for another place, is a different area.
        assertEquals(2, import(listOf(circle.copy(name = "Parents"), circle.copy(radiusMetres = 300))))
        assertEquals(4, runBlocking { db.geofenceDao().getAllGeofences().first() }.size)
    }
}

package com.locapeer.settings

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MapChoicesTest {
    @Test
    fun `the map remembers its style and view, and can follow the phone again`() = runBlocking {
        val prefs = AppPreferences(RuntimeEnvironment.getApplication())
        assertNull(prefs.settings.first().mapDark)
        assertEquals(false, prefs.settings.first().mapTilted)
        prefs.setMapDark(false)
        prefs.setMapTilted(true)
        assertEquals(false, prefs.settings.first().mapDark)
        assertEquals(true, prefs.settings.first().mapTilted)
        prefs.setMapDark(null)
        assertNull(prefs.settings.first().mapDark)
    }
}

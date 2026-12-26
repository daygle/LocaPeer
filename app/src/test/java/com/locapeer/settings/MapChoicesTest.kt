package com.locapeer.settings

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        prefs.awaitChoices(dark = false, tilted = true)
        prefs.setMapDark(null)
        prefs.awaitChoices(dark = null, tilted = true)
    }

    /** The settings are cached, and a write reaches the cache a moment later. */
    private suspend fun AppPreferences.awaitChoices(dark: Boolean?, tilted: Boolean) = withTimeout(10_000) {
        settings.first { it.mapDark == dark && it.mapTilted == tilted }
        Unit
    }
}

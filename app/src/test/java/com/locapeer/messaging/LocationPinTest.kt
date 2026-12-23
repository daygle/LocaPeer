package com.locapeer.messaging

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LocationPinTest {
    @Test
    fun `an OpenStreetMap link with a marker is a shared location`() {
        for (host in listOf("www.openstreetmap.org", "openstreetmap.org", "www.osm.org", "OSM.org")) {
            val pin = detectLocationPin("I am here: https://$host/?mlat=51.5&mlon=-0.12#map=16/51.5/-0.12")
            assertEquals(host, 51.5, pin!!.lat, 0.0)
            assertEquals(host, -0.12, pin.lng, 0.0)
        }
    }

    @Test
    fun `another site's link stays a link, whatever its parameters say`() {
        assertNull(detectLocationPin("https://example.com/?mlat=51.5&mlon=-0.12"))
        assertNull(detectLocationPin("https://openstreetmap.org.example.com/?mlat=51.5&mlon=-0.12"))
        assertNull(detectLocationPin("https://www.openstreetmap.org/?mlat=NaN&mlon=-0.12"))
        assertNull(detectLocationPin("https://www.openstreetmap.org/copyright"))
    }
}

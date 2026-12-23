package com.locapeer.beacon

import android.app.Application
import android.location.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReportedFixTest {
    private val before = ReportedFix(
        lat = 1.0, lng = 2.0, accuracy = 5f, speed = 20f, bearing = 90f, altitude = 300.0,
        capturedAtMs = 1_000L, provider = "gps", elapsedNanos = 1L,
    )

    /** A network fix: a position with no speed, bearing or altitude. */
    private val network = Location("network").apply {
        latitude = 3.0
        longitude = 4.0
        accuracy = 40f
        time = 2_000L
        elapsedRealtimeNanos = 2L
    }
    private val moved = before.copy(
        lat = 3.0, lng = 4.0, accuracy = 40f, capturedAtMs = 2_000L, provider = "network", elapsedNanos = 2L,
    )

    @Test fun `a live fix brings its own speed and bearing, and keeps the altitude`() {
        assertEquals(moved.copy(speed = 7f, bearing = 0f), before.followedBy(network, 7f))
        assertEquals(moved.copy(speed = 0f, bearing = 0f), before.followedBy(network, null))
    }

    @Test fun `a one-shot fix keeps what it doesn't say`() = assertEquals(moved, before.replacedBy(network))

    @Test fun `a one-shot fix brings what it does say`() {
        val gps = Location(network).apply { speed = 1f; bearing = 45f; altitude = 10.0 }
        assertEquals(moved.copy(speed = 1f, bearing = 45f, altitude = 10.0), before.replacedBy(gps))
    }

    @Test fun `there is no position until the first fix`() {
        assertFalse(ReportedFix().hasPosition)
        assertTrue(ReportedFix().movedTo(network).hasPosition)
    }
}

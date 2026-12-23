package com.locapeer.beacon

import android.app.Application
import android.location.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SpeedEstimatorTest {
    private val estimator = SpeedEstimator()

    /** 0.01 degrees of latitude is about 1,106 m. */
    private fun fix(atSec: Long, lat: Double, accuracyM: Float = 10f, speedMps: Float? = null) = Location("test").apply {
        latitude = lat
        longitude = 0.0
        accuracy = accuracyM
        elapsedRealtimeNanos = atSec * 1_000_000_000L
        speedMps?.let { speed = it }
    }

    @Test fun `the fix's own speed is used when it has one`() =
        assertEquals(3f, estimator.estimate(fix(100, 0.0, speedMps = 3f), moving = false)!!, 0f)

    @Test fun `without one it follows the distance from the previous fix`() {
        assertNull(estimator.estimate(fix(100, 0.0), moving = false))
        // (1,106 m - 20 m of uncertainty) / 100 s
        assertEquals(10.9f, estimator.estimate(fix(200, 0.01), moving = false)!!, 0.1f)
    }

    @Test fun `coarse fixes read as still when parked, but not mid-trip`() {
        estimator.estimate(fix(100, 0.0, accuracyM = 600f), moving = false)
        assertEquals(0f, estimator.estimate(fix(200, 0.01, accuracyM = 600f), moving = false)!!, 0f)
        // Only 150 m of the uncertainty is taken off once moving.
        assertEquals(9.6f, estimator.estimate(fix(300, 0.02, accuracyM = 600f), moving = true)!!, 0.1f)
    }

    @Test fun `a gap of over four minutes gives no speed`() {
        estimator.estimate(fix(100, 0.0), moving = false)
        assertNull(estimator.estimate(fix(341, 0.01), moving = false))
    }
}

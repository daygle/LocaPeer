package com.locapeer.subscriber

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A relay hands a day's tracking alerts over again after a restart; each may only be shown once. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SeenTrackingAlertsTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun `a tracking alert is accepted once per contact`() {
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-1", createdAt = 200))
        assertFalse(SeenArrivals.acceptTrackingAlert(context, "alex", "event-1", createdAt = 200))
        // A different alert still counts, even when it arrives late.
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-2", createdAt = 100))
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "sam", "event-1", createdAt = 200))
    }

    @Test
    fun `a failed alert can be forgotten without losing newer events`() {
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-1", createdAt = 200))
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-2", createdAt = 201))
        SeenArrivals.forget(context, "alex", "event-1", tracking = true)
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-1", createdAt = 200))
        assertFalse(SeenArrivals.acceptTrackingAlert(context, "alex", "event-2", createdAt = 201))
    }

    @Test
    fun `tracking alerts and arrivals do not hide each other, and both go with the contact`() {
        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-1", createdAt = 200))
        assertTrue(SeenArrivals.accept(context, "alex", "event-1", "Home", createdAt = 200))

        SeenArrivals.clear(context, "alex")

        assertTrue(SeenArrivals.acceptTrackingAlert(context, "alex", "event-1", createdAt = 200))
        assertTrue(SeenArrivals.accept(context, "alex", "event-1", "Home", createdAt = 200))
    }
}

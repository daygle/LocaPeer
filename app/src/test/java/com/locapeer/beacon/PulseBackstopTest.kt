package com.locapeer.beacon

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import com.locapeer.onboarding.PermissionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PulseBackstopTest {
    private val app = RuntimeEnvironment.getApplication()
    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
    private val min = 60_000L

    @Before fun setUp() = ShadowAlarmManager.setCanScheduleExactAlarms(true)

    /** How far away the only alarm is, or null if there is none. */
    private fun alarmInMs(): Long? = alarms.scheduledAlarms.also { assert(it.size <= 1) }
        .firstOrNull()?.let { it.triggerAtMs - android.os.SystemClock.elapsedRealtime() }

    @Test fun `a new service replaces the alarm that the last one left behind`() {
        PulseBackstop(app).arm(min, isSos = false, lowBattery = false)
        assertEquals(15 * min + 90_000L, alarmInMs())
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        // The service died, and its restart was refused.
        PulseBackstop(app).armRestart(restartDelayMs(startedByAlarm = false))
        assertEquals(min, alarmInMs())
    }

    @Test fun `a refused start by the alarm waits longer`() {
        PulseBackstop(app).armRestart(restartDelayMs(startedByAlarm = true))
        assertEquals(15 * min, alarmInMs())
    }

    /** The app in the background, where the system may refuse to start the service. */
    private fun app(refuses: Boolean) = object : ContextWrapper(app) {
        var starts = 0
        override fun startForegroundService(service: Intent): ComponentName? {
            starts++
            check(!refuses) { "refused" }
            return service.component
        }
    }

    private fun grantLocation() = shadowOf(app).grantPermissions(
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION
    )

    @Test fun `the alarm starts a dead service, but not without all-the-time location`() {
        val phone = app(refuses = false)
        assertFalse(wakeService(phone, isRunning = false, isRetry = false))
        assertEquals(0, phone.starts)
        grantLocation()
        assertTrue(wakeService(phone, isRunning = false, isRetry = false))
        assertEquals(1, phone.starts)
    }

    @Config(sdk = [29])
    @Test fun `Android 10 restarts with location while using the app`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(wakeService(app(refuses = false), isRunning = false, isRetry = false))
        assertTrue(PermissionManager.canRestartUnattended(app))
    }

    @Test fun `a refused start is retried once with an exact alarm`() {
        grantLocation()
        assertTrue(wakeService(app(refuses = true), isRunning = false, isRetry = false))
        assertEquals(min, alarmInMs())
        assertFalse(wakeService(app(refuses = true), isRunning = false, isRetry = true))
    }

    @Test fun `a refused start without exact alarms stays down`() {
        grantLocation()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(wakeService(app(refuses = true), isRunning = false, isRetry = false))
        assertNull(alarmInMs())
        assertTrue(wakeService(app(refuses = true), isRunning = true, isRetry = false))
    }

    @Test fun `switching sharing off leaves no alarm`() {
        PulseBackstop(app).arm(min, isSos = false, lowBattery = false)
        PulseBackstop(app).cancel()
        assertNull(alarmInMs())
    }
}

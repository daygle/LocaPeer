package com.locapeer.beacon

import android.app.AlarmManager
import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun `switching sharing off leaves no alarm`() {
        PulseBackstop(app).arm(min, isSos = false, lowBattery = false)
        PulseBackstop(app).cancel()
        assertNull(alarmInMs())
    }
}

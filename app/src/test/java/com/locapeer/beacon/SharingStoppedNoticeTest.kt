package com.locapeer.beacon

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import com.locapeer.onboarding.PermissionManager
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SharingStoppedNoticeTest {
    private val app = RuntimeEnvironment.getApplication()
    private val tray = app.getSystemService(NotificationManager::class.java)

    private fun notice(sharing: Boolean = true, sos: Boolean = false): SharingStoppedNotice {
        val prefs = mock(AppPreferences::class.java)
        runBlocking { `when`(prefs.heartbeatEnabledStrict()).thenReturn(sharing) }
        `when`(prefs.settings).thenReturn(flowOf(AppSettings(heartbeatEnabled = sharing, sosActive = sos)))
        return SharingStoppedNotice(app, prefs, com.locapeer.notifications.NotificationHistory(tray, mock(com.locapeer.data.dao.NotificationRecordDao::class.java)))
    }

    private fun shown() = shadowOf(tray).getNotification(NOTIF_ID_SHARING_STOPPED)

    @Test fun `shown once each time the service stopped, and gone when it runs again`() = runBlocking {
        val notice = notice()
        notice.onServiceRunning().join()
        notice.show().join()
        assertTrue(shown() != null)

        // Dismissed: a later attempt that fails too says nothing new.
        tray.cancelAll()
        notice.show().join()
        assertNull(shown())

        notice.onServiceRunning().join()
        notice.show().join()
        assertTrue(shown() != null)
        notice.onServiceRunning().join()
        assertNull(shown())
    }

    @Test fun `silent if sharing never ran, or was switched off`() = runBlocking {
        notice().show().join()
        assertNull(shown())
        notice(sharing = false).onServiceRunning().join()
        notice(sharing = false).show().join()
        assertNull(shown())
    }

    @Test fun `an SOS counts with sharing off`() = runBlocking {
        val notice = notice(sharing = false, sos = true)
        notice.onServiceRunning().join()
        notice.show().join()
        assertTrue(shown() != null)
    }

    @Test fun `unreadable settings count as on, unless the service was switched off`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.heartbeatEnabledStrict()).thenAnswer { throw IOException("unreadable") }
        val notice = SharingStoppedNotice(app, prefs, com.locapeer.notifications.NotificationHistory(tray, mock(com.locapeer.data.dao.NotificationRecordDao::class.java)))
        notice.onServiceRunning().join()
        notice.onServiceSwitchedOff().join()
        notice.show().join()
        assertNull(shown())
        notice.onServiceRunning().join()
        notice.show().join()
        assertTrue(shown() != null)
    }

    @Test fun `a tap leads to the permissions if one is missing`() = runBlocking {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        fun target() = shadowOf(shown().contentIntent).savedIntent.getStringExtra("navigateTo")
        val notice = notice()
        notice.onServiceRunning().join()
        notice.show().join()
        assertEquals("permissions", target())

        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION
        )
        notice.onServiceRunning().join()
        notice.show().join()
        assertNull(target())
    }

    @Test fun `restarting unattended needs all-the-time location and an exact alarm`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertFalse(PermissionManager.canRestartUnattended(app))
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertTrue(PermissionManager.canRestartUnattended(app))
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(PermissionManager.canRestartUnattended(app))
    }
}

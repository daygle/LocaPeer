package com.locapeer.sos

import android.Manifest
import android.app.Application
import android.os.Looper
import com.locapeer.beacon.ACTION_SOS_OFF
import com.locapeer.beacon.ACTION_SOS_ON
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SosManagerTest {
    private val prefs = mock(AppPreferences::class.java)
    private val sos = SosManager(RuntimeEnvironment.getApplication(), prefs)

    @Test fun `an SOS survives a restart that the system refuses`() {
        sos.onServiceStartRefused(null)
        assertTrue(sos.shouldResumeSos(persisted = true))
        sos.onServiceSosChanged(true)
        sos.onServiceStartRefused(null)
        assertFalse(sos.isSosActive.value)
        assertTrue(sos.shouldResumeSos(persisted = true))
    }

    @Test fun `pressing the button is saved before the service acts on it`() = runBlocking {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(sos.activateSos())
        verify(prefs, timeout(5_000L)).setSosActive(true)
        sos.deactivateSos()
        verify(prefs, timeout(5_000L)).setSosActive(false)
    }

    @Test fun `an SOS that could not start yet starts with the next attempt`() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(sos.activateSos())
        sos.onServiceStartRefused(ACTION_SOS_ON)
        assertFalse(sos.isSosStarting.value)
        assertTrue(sos.shouldResumeSos(persisted = false))
    }

    private fun allowLocation() =
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

    @Test fun `an SOS that does not start is reported until it starts after all`() {
        allowLocation()
        assertTrue(sos.activateSos())
        assertFalse(sos.startFailed.value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertTrue(sos.startFailed.value)
        sos.onServiceSosChanged(true)
        assertFalse(sos.startFailed.value)
        assertNotNull(sos.activeSinceMs.value)
        sos.onServiceSosChanged(false)
        assertNull(sos.activeSinceMs.value)
        assertFalse(sos.startFailed.value)
    }

    @Test fun `a refused start and a lost service are reported, a normal stop is not`() {
        allowLocation()
        assertTrue(sos.activateSos())
        sos.onServiceStartRefused(ACTION_SOS_ON)
        assertTrue(sos.startFailed.value)
        sos.onServiceSosChanged(true)
        sos.onServiceDestroyed()
        assertTrue(sos.startFailed.value)
        sos.onServiceSosChanged(true)
        sos.onServiceSosChanged(false)
        sos.onServiceDestroyed()
        assertFalse(sos.startFailed.value)
    }

    @Test fun `one the user gives up on does not start later`() {
        allowLocation()
        assertTrue(sos.activateSos())
        sos.onServiceStartRefused(ACTION_SOS_ON)
        sos.dropFailedStart()
        assertFalse(sos.startFailed.value)
        assertFalse(sos.shouldResumeSos(persisted = true))
    }

    @Test fun `giving up on one that had been running lets those alerted know`() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        allowLocation()
        sos.onServiceSosChanged(true)
        sos.onServiceDestroyed()
        sos.dropFailedStart()
        assertNull("nobody was alerted", app.nextStartedService)
        AlertedContacts.add(RuntimeEnvironment.getApplication(), "contact")
        sos.onServiceSosChanged(true)
        sos.onServiceDestroyed()
        sos.dropFailedStart()
        assertEquals(ACTION_SOS_OFF, app.nextStartedService?.action)
    }

    @Test fun `ending an SOS counts even if the service can't start for it`() {
        sos.onServiceStartRefused(ACTION_SOS_OFF)
        assertFalse(sos.shouldResumeSos(persisted = true))
    }
}

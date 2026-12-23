package com.locapeer.sos

import android.app.Application
import com.locapeer.beacon.ACTION_SOS_OFF
import com.locapeer.beacon.ACTION_SOS_ON
import com.locapeer.settings.AppPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SosManagerTest {
    private val sos = SosManager(RuntimeEnvironment.getApplication(), mock(AppPreferences::class.java))

    @Test fun `an SOS survives a restart that the system refuses`() {
        sos.onServiceStartRefused(null)
        assertTrue(sos.shouldResumeSos(persisted = true))
        sos.onServiceSosChanged(true)
        sos.onServiceStartRefused(null)
        assertFalse(sos.isSosActive.value)
        assertTrue(sos.shouldResumeSos(persisted = true))
    }

    @Test fun `a refused SOS does not start by itself later`() {
        sos.onServiceStartRefused(ACTION_SOS_ON)
        assertFalse(sos.shouldResumeSos(persisted = false))
    }

    @Test fun `ending an SOS counts even if the service can't start for it`() {
        sos.onServiceStartRefused(ACTION_SOS_OFF)
        assertFalse(sos.shouldResumeSos(persisted = true))
    }
}

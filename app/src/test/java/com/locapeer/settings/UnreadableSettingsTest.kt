package com.locapeer.settings

import android.app.Application
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.locapeer.sharing.mayBeSupervisedBy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** A settings file that can't be read must not look like one that says "not supervised". */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class UnreadableSettingsTest {
    private val stored = emptyPreferences()

    private fun failing(times: Int, error: () -> Exception): Flow<Preferences> {
        var left = times
        return flow {
            if (left-- > 0) throw error()
            emit(stored)
        }
    }

    @Test fun `reading goes on until it works`() = runBlocking {
        assertEquals(listOf(null, null, stored), failing(2) { IOException("busy") }.nullWhileUnreadable(retryMs = 1).toList())
    }

    @Test fun `any other failure is not hidden`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { failing(1) { IllegalStateException() }.nullWhileUnreadable(retryMs = 1).toList() }
        }
    }

    @Test fun `the supervisor's locks and the app lock hold while nothing can be read`() {
        val unknown = AppSettings(unreadable = true)
        assertTrue(unknown.supervisionActive)
        assertTrue(unknown.needsAppUnlock)
        assertFalse(AppSettings().needsAppUnlock)
        assertTrue(unknown.mayBeSupervisedBy("anyone"))
        assertFalse(AppSettings().supervisionActive)
        assertFalse(AppSettings().mayBeSupervisedBy("anyone"))
    }

    @Test fun `only the supervisor is protected once the settings are known`() {
        val supervised = AppSettings(supervisedModeEnabled = true, supervisorPubkey = "ab")
        assertTrue(supervised.mayBeSupervisedBy(listOf("cd", "AB")))
        assertFalse(supervised.mayBeSupervisedBy("cd"))
        assertFalse(supervised.copy(supervisionPending = true).mayBeSupervisedBy("ab"))
    }

    @Test fun `routine location sharing requires readable settings and the enable switch`() {
        assertTrue(AppSettings().canShareRoutineLocation)
        assertFalse(AppSettings(heartbeatEnabled = false).canShareRoutineLocation)
        assertFalse(AppSettings(unreadable = true).canShareRoutineLocation)
    }
}

package com.locapeer.supervised

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.R
import com.locapeer.supervised.SupervisionChangeReporter.Areas
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SettingsChangeLineTextTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun `a change that concerns no contact is still named`() {
        assertEquals(app.getString(R.string.change_schedule), settingsChangeLine(app, Areas.GLOBAL_SCHEDULE, null))
        assertEquals(app.getString(R.string.change_temp_end), settingsChangeLine(app, Areas.TEMP_SHARE_END, "Alice"))
    }

    @Test fun `a change toward a contact needs the name`() {
        assertEquals(app.getString(R.string.change_pause, "Alice"), settingsChangeLine(app, Areas.PAUSE, "Alice"))
        assertEquals(app.getString(R.string.change_generic), settingsChangeLine(app, Areas.PAUSE, null))
        assertEquals(app.getString(R.string.change_generic), settingsChangeLine(app, "UNKNOWN", "Alice"))
    }
}

package com.locapeer.map

import android.app.Application
import android.os.PowerManager
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The map's warning that Android may stop the app to save battery. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class BatteryWarningTest {
    @get:Rule val compose = createComposeRule()

    private val app = RuntimeEnvironment.getApplication()

    private fun setExempt(exempt: Boolean) =
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, exempt)

    @Test fun `it is due until the app is exempt`() {
        assertTrue(BatteryWarning.isDue(app))
        setExempt(true)
        assertFalse(BatteryWarning.isDue(app))
    }

    @Test fun `once dismissed it returns only if the exemption is taken back`() {
        BatteryWarning.dismiss(app)
        assertFalse(BatteryWarning.isDue(app))
        setExempt(true)
        assertFalse(BatteryWarning.isDue(app))
        setExempt(false)
        assertTrue(BatteryWarning.isDue(app))
    }

    @Test fun `it can be fixed or dismissed`() {
        val tapped = mutableListOf<String>()
        compose.setContent { BatteryBanner(visible = true, onFix = { tapped += "fix" }, onDismiss = { tapped += "dismiss" }) }
        compose.onNodeWithText(app.getString(R.string.onboarding_disable_optimizations)).performClick()
        compose.onNodeWithText(app.getString(R.string.history_cd_dismiss)).performClick()
        assertEquals(listOf("fix", "dismiss"), tapped)
    }
}

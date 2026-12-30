package com.locapeer.map

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Application
import android.app.NotificationManager
import android.location.LocationManager
import android.os.PowerManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.R
import com.locapeer.map.MapWarning.ALERTS_NEED_SHARING
import com.locapeer.map.MapWarning.BACKGROUND_LOCATION
import com.locapeer.map.MapWarning.BATTERY
import com.locapeer.map.MapWarning.LOCATION_OFF
import com.locapeer.map.MapWarning.LOCATION_PERMISSION
import com.locapeer.map.MapWarning.NOTIFICATIONS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The map's warnings about what sharing needs. Everything is missing at first. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class MapWarningTest {
    @get:Rule val compose = createComposeRule()

    private val app = RuntimeEnvironment.getApplication()

    private fun current(
        sharing: Boolean = true, alerts: Boolean = false, nowMs: Long = System.currentTimeMillis()
    ) = MapWarning.current(app, sharing, alerts, nowMs)
    private fun setLocationOn(on: Boolean) =
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(on)
    private fun setNotifications(on: Boolean) =
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(on)
    private fun setExempt(exempt: Boolean) =
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, exempt)

    @Before fun setUp() {
        setLocationOn(false)
        setNotifications(false)
        setExempt(false)
    }

    @Test fun `the most serious one comes first, until all are fixed`() {
        assertEquals(LOCATION_PERMISSION, current())
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        assertEquals(LOCATION_OFF, current())
        setLocationOn(true)
        assertEquals(BACKGROUND_LOCATION, current())
        shadowOf(app).grantPermissions(ACCESS_BACKGROUND_LOCATION)
        assertEquals(NOTIFICATIONS, current())
        setNotifications(true)
        assertEquals(BATTERY, current())
        setExempt(true)
        assertNull(current())
    }

    @Test fun `with sharing off the location permissions are not missed`() {
        assertEquals(NOTIFICATIONS, current(sharing = false))
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        setLocationOn(true)
        assertEquals(NOTIFICATIONS, current(sharing = false))
    }

    @Test fun `alerts about contacts need sharing on`() {
        setNotifications(true)
        assertEquals(ALERTS_NEED_SHARING, current(sharing = false, alerts = true))
        assertEquals(BATTERY, current(sharing = false, alerts = false))
        ALERTS_NEED_SHARING.dismiss(app)
        assertEquals(BATTERY, current(sharing = false, alerts = true))
        // Switching sharing on fixes it, so it warns again if sharing is switched off later.
        current(sharing = true, alerts = true)
        assertEquals(ALERTS_NEED_SHARING, current(sharing = false, alerts = true))
    }

    @Test fun `a dismissed one returns after a week, or once it was fixed and comes back`() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION, ACCESS_BACKGROUND_LOCATION)
        setLocationOn(true)
        setNotifications(true)
        val now = System.currentTimeMillis()
        val dayMs = 24 * 60 * 60_000L
        BATTERY.dismiss(app)
        assertNull(current(nowMs = now + 6 * dayMs))
        assertEquals(BATTERY, current(nowMs = now + 8 * dayMs))

        setExempt(true)
        assertNull(current())
        setExempt(false)
        assertEquals(BATTERY, current())
    }

    @Test fun `one that must not remind again stays away`() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION, ACCESS_BACKGROUND_LOCATION)
        setLocationOn(true)
        NOTIFICATIONS.dismiss(app, forever = true)
        // The others still show.
        assertEquals(BATTERY, current())
        BATTERY.dismiss(app, forever = true)
        assertNull(current(nowMs = System.currentTimeMillis() + 3_650L * 24 * 60 * 60_000))
        setExempt(true)
        assertNull(current())
        setExempt(false)
        assertNull(current())
    }

    @Test fun `switching sharing off and on does not bring a dismissed one back`() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        setLocationOn(true)
        BACKGROUND_LOCATION.dismiss(app)
        assertEquals(NOTIFICATIONS, current(sharing = false))
        assertEquals(NOTIFICATIONS, current())
    }

    @Test fun `a warning can be fixed or dismissed, a serious one only fixed`() {
        val tapped = mutableListOf<String>()
        val shown = androidx.compose.runtime.mutableStateOf<MapWarning?>(BATTERY)
        compose.setContent {
            MapWarningBanner(shown.value, onFix = { tapped += "fix $it" }, onDismiss = { it, forever -> tapped += "dismiss $it $forever" })
        }
        compose.onNodeWithText(app.getString(R.string.onboarding_disable_optimizations)).performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.history_cd_dismiss)).performClick()
        compose.onNodeWithText(app.getString(R.string.map_warning_never)).performClick()
        shown.value = LOCATION_PERMISSION
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.scan_grant_permission)).performClick()
        compose.onAllNodesWithContentDescription(app.getString(R.string.history_cd_dismiss)).assertCountEquals(0)
        compose.onAllNodesWithText(app.getString(R.string.map_warning_never)).assertCountEquals(0)
        assertEquals(listOf("fix BATTERY", "dismiss BATTERY false", "dismiss BATTERY true", "fix LOCATION_PERMISSION"), tapped)
    }
}

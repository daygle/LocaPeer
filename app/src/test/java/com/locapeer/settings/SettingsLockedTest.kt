package com.locapeer.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.R
import com.locapeer.supervised.SupervisedModeManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.annotation.Config

/** The lock on the screens opened from the settings, such as the relays. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SettingsLockedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var session by mutableStateOf(SettingsAccessSession())
    private val supervised = AppSettings(
        supervisedModeEnabled = true, supervisorPubkey = "a".repeat(64)
    )

    private fun show(settings: AppSettings) {
        val vm = mock(SettingsViewModel::class.java)
        `when`(vm.supervisionSettings).thenReturn(MutableStateFlow(settings))
        `when`(vm.unlockState).thenReturn(MutableStateFlow(SupervisedModeManager.UnlockState.Idle))
        compose.setContent { SettingsLocked(session, onNavigateBack = {}, vm = vm) { Text("relays") } }
    }

    private fun assertLocked() {
        compose.onNodeWithText("relays").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.gate_title)).assertIsDisplayed()
    }

    @Test
    fun `a supervised phone needs an approval, and a new one in a new session`() {
        assertTrue(supervised.supervisionActive)
        show(supervised)
        assertLocked()
        compose.runOnIdle { session.unlocked = true }
        compose.onNodeWithText("relays").assertIsDisplayed()
        compose.runOnIdle { session = SettingsAccessSession() }
        assertLocked()
    }

    @Test
    fun `without supervision nothing is locked`() {
        show(AppSettings())
        compose.onNodeWithText("relays").assertIsDisplayed()
    }
}

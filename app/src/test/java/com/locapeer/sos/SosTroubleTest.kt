package com.locapeer.sos

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.R
import com.locapeer.map.SosTroubleBanner
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.sos.SosTrouble.NOT_ACCEPTED
import com.locapeer.sos.SosTrouble.NOT_STARTED
import com.locapeer.sos.SosTrouble.NO_CONTACTS
import com.locapeer.sos.SosTrouble.NO_LOCATION
import com.locapeer.sos.SosTrouble.OFFLINE
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** When the user is warned that their own SOS alerts nobody. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class SosTroubleTest {
    @get:Rule val compose = createComposeRule()

    private fun trouble(
        secondsOn: Int?, acceptedSecondsAgo: Int? = null, hasPosition: Boolean = true, startFailed: Boolean = false,
        hasContacts: Boolean = true, isOnline: Boolean = true
    ): SosTrouble? {
        val now = 10_000_000L
        return sosTrouble(
            sinceMs = secondsOn?.let { now - it * 1000 }, startFailed = startFailed,
            sent = SosDeliveryState(hasPosition, acceptedSecondsAgo?.let { now - it * 1000 }),
            hasContacts = hasContacts, isOnline = isOnline, nowMs = now
        )
    }

    @Test fun `off, there is none unless it failed to start`() {
        assertNull(trouble(secondsOn = null, isOnline = false, hasPosition = false, hasContacts = false))
        assertEquals(NOT_STARTED, trouble(secondsOn = null, startFailed = true))
    }

    @Test fun `the first alert gets a moment, then the reason is given`() {
        assertNull(trouble(secondsOn = 10, isOnline = false))
        assertEquals(OFFLINE, trouble(secondsOn = 15, isOnline = false))
        assertEquals(NOT_ACCEPTED, trouble(secondsOn = 15))
        assertEquals(NO_LOCATION, trouble(secondsOn = 15, hasPosition = false, isOnline = false))
        assertEquals(NO_CONTACTS, trouble(secondsOn = 1, hasContacts = false))
    }

    @Test fun `an accepted alert ends the warning, until they stop getting out`() {
        assertNull(trouble(secondsOn = 300, acceptedSecondsAgo = 50))
        assertEquals(OFFLINE, trouble(secondsOn = 300, acceptedSecondsAgo = 60, isOnline = false))
        // Accepted in an earlier SOS.
        assertEquals(NOT_ACCEPTED, trouble(secondsOn = 20, acceptedSecondsAgo = 30))
    }

    @Test fun `only an answer to an SOS alert counts`() = runBlocking {
        val answers = MutableSharedFlow<String>(replay = 5)
        val delivery = SosDelivery(mock(NostrRelayClient::class.java, Answer { answers }))
        delivery.onSending("sos")
        answers.emit("message")
        assertNull(delivery.state.value.acceptedAtMs)
        answers.emit("sos")
        val _ = withTimeout(5_000) { delivery.state.first { it.acceptedAtMs != null } }
    }

    @Test fun `the banner offers what can be done`() {
        val app = RuntimeEnvironment.getApplication()
        val tapped = mutableListOf<String>()
        val shown = mutableStateOf(NOT_STARTED)
        compose.setContent {
            SosTroubleBanner(
                shown.value, locationOff = true, onTryAgain = { tapped += "again" },
                onOpenLocationSettings = { tapped += "settings" }, onGiveUp = { tapped += "give up" }
            )
        }
        compose.onNodeWithText(app.getString(R.string.common_try_again)).performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.history_cd_dismiss)).performClick()
        shown.value = NO_LOCATION
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.map_location_off_action)).performClick()
        shown.value = OFFLINE
        compose.waitForIdle()
        compose.onAllNodesWithText(app.getString(R.string.map_location_off_action)).assertCountEquals(0)
        assertEquals(listOf("again", "give up", "settings"), tapped)
    }
}

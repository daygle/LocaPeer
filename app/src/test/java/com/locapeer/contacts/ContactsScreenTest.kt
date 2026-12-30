package com.locapeer.contacts

import android.app.Application
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.OnBackPressedDispatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.ui.theme.LocaPeerTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w360dp-h900dp-xhdpi")
class ContactsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private var shownOnMap: String? = null
    private lateinit var back: OnBackPressedDispatcher

    /** Ann has shared a location; Bob has not, unless [contacts] is given. */
    private fun show(contacts: List<ContactItem>? = null) {
        val now = System.currentTimeMillis()
        val ann = HeartbeatEntity(
            deviceId = "ann", displayName = "Ann", timestamp = now, lat = 1.0, lng = 1.0, accuracy = 5f,
            battery = 50, motionState = "still", receivedAt = now, expectedIntervalSeconds = 300
        )
        val vm = Mockito.mock(ContactsViewModel::class.java)
        Mockito.`when`(vm.contacts).thenReturn(
            MutableStateFlow(contacts ?: listOf(contact("Ann", ann), contact("Bob", null)))
        )
        Mockito.`when`(vm.pendingRequestCount).thenReturn(MutableStateFlow(0))
        Mockito.`when`(vm.messages).thenReturn(MutableSharedFlow())
        Mockito.`when`(vm.formatLastSeen(Mockito.anyLong(), Mockito.anyLong())).thenReturn("Just now")
        compose.setContent {
            back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            LocaPeerTheme(dynamicColor = false) {
                ContactsScreen(onNavigateToChat = { _, _ -> }, onNavigateToMap = { shownOnMap = it }, vm = vm)
            }
        }
    }

    private fun contact(name: String, heartbeat: HeartbeatEntity?) = ContactItem(
        peer = PeerEntity(name.lowercase(), name, name.lowercase(), "", PeerEntity.ROLE_SEND_RECEIVE),
        lastHeartbeat = heartbeat,
        config = null,
        updateState = if (heartbeat == null) ContactUpdateState.NO_UPDATE_YET else ContactUpdateState.LAST_UPDATED,
        evaluatedAtMs = 0
    )

    /** Rows are sorted by name, so Ann is 0 and Bob is 1. */
    private fun openMenu(row: Int) = compose.onAllNodesWithContentDescription("More options")[row].performClick()

    @Test
    fun `the menu can not open the map for a contact without a location`() {
        show()
        openMenu(1)
        compose.onNodeWithText("Show on map").assertIsNotEnabled()
    }

    @Test
    fun `the menu opens the map for a contact with a location`() {
        show()
        openMenu(0)
        compose.onNodeWithText("Show on map").assertIsEnabled().performClick()
        assertEquals("ann", shownOnMap)
    }

    @Test
    fun `select starts with one contact and back cancels it`() {
        show()
        openMenu(0)
        compose.onNodeWithText("Select").performClick()
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.runOnUiThread { back.onBackPressed() }
        compose.onNodeWithText("Contacts").assertIsDisplayed()
        compose.onNodeWithText("1 selected").assertDoesNotExist()
    }

    @Test
    fun `a search without a match says so`() {
        show()
        compose.onNodeWithContentDescription("Search").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("zzz")
        compose.onNodeWithText("No results for \"zzz\"").assertIsDisplayed()
    }

    @Test
    fun `last seen sort follows arrival time shown in each row`() {
        val now = System.currentTimeMillis()
        // Ann's sender clock is ahead, but Bob's update arrived more recently here.
        val ann = HeartbeatEntity(
            deviceId = "ann", displayName = "Ann", timestamp = now, lat = 1.0, lng = 1.0, accuracy = 5f,
            battery = 50, motionState = "still", receivedAt = now - 7_200_000, expectedIntervalSeconds = 300
        )
        val bob = HeartbeatEntity(
            deviceId = "bob", displayName = "Bob", timestamp = now - 3_600_000, lat = 1.0, lng = 1.0, accuracy = 5f,
            battery = 50, motionState = "still", receivedAt = now, expectedIntervalSeconds = 300
        )
        show(listOf(contact("Ann", ann), contact("Bob", bob)))
        compose.onNodeWithContentDescription("Sort").performClick()
        compose.onNodeWithText("Last Seen").performClick()
        val annTop = compose.onNodeWithText("Ann").fetchSemanticsNode().boundsInRoot.top
        val bobTop = compose.onNodeWithText("Bob").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Bob's newer arrival should appear above Ann", bobTop < annTop)
    }
}

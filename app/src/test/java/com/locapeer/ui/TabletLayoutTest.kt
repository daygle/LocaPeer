package com.locapeer.ui

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class TabletLayoutTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController

    @Test
    fun `phones keep the bottom menu and one screen at a time, either way up`() {
        val phone = WindowLayout(sideMenu = false, twoPanes = false)
        assertEquals(phone, windowLayout(411.dp, 731.dp))
        assertEquals(phone, windowLayout(960.dp, 440.dp))
    }

    @Test
    fun `a tablet has the side menu, and two panes where they fit`() {
        assertEquals(WindowLayout(sideMenu = true, twoPanes = false), windowLayout(603.dp, 1072.dp))
        assertEquals(WindowLayout(sideMenu = true, twoPanes = true), windowLayout(1072.dp, 603.dp))
        assertEquals(WindowLayout(sideMenu = true, twoPanes = true), windowLayout(1280.dp, 720.dp))
    }

    @Test
    fun `each screen is beside the list it belongs to`() {
        for (route in listOf("messages", "chat/{peerId}", "groupchat/{circleId}", "circle-edit")) {
            assertEquals(route, ListPane.MESSAGES, listPaneFor(route, null))
        }
        for (route in listOf("contacts", "peer-sharing/{peerId}/{peerName}/privacy", "pending-requests", "share-request")) {
            assertEquals(route, ListPane.CONTACTS, listPaneFor(route, null))
        }
        for (route in listOf("settings", "settings/privacy", "about", "relays", "notification-history")) {
            assertEquals(route, ListPane.SETTINGS, listPaneFor(route, null))
        }
        for (route in listOf("map", "invite", "history-tab", "share-to")) {
            assertNull(route, listPaneFor(route, ListPane.SETTINGS))
        }
    }

    @Test
    fun `a screen with several ways in stays beside the list it was opened from`() {
        for (route in listOf("geofences", "schedule", "history-report")) {
            assertEquals(route, ListPane.CONTACTS, listPaneFor(route, ListPane.CONTACTS))
            assertEquals(route, ListPane.SETTINGS, listPaneFor(route, ListPane.SETTINGS))
            assertNull(route, listPaneFor(route, null))
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h731dp")
    fun `on a phone the chat takes the whole screen`() {
        show()
        compose.onNodeWithText("Bottom menu").assertIsDisplayed()
        compose.onNodeWithText("List").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land")
    fun `on a tablet the chats stay beside the open chat, which Back closes at once`() {
        show()
        compose.onNodeWithText("Bottom menu").assertDoesNotExist()
        compose.onNodeWithText("Open Maya").performClick()
        compose.onNodeWithText("Chat maya").assertIsDisplayed()
        compose.onNodeWithText("Open Sam").performClick()
        compose.onNodeWithText("Chat maya").assertDoesNotExist()
        compose.onNodeWithText("List").assertIsDisplayed()
        val list = compose.onNodeWithText("List").getUnclippedBoundsInRoot()
        val chat = compose.onNodeWithText("Chat sam").getUnclippedBoundsInRoot()
        assertTrue("$chat is not beside $list", chat.left >= list.right)

        back()
        compose.onNodeWithText("Nothing open").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land")
    fun `chats opened from the map replace each other too`() {
        show(start = "map")
        compose.runOnIdle { nav.navigate("chat/maya") }
        compose.onNodeWithText("Open Sam").performClick()
        compose.onNodeWithText("Chat sam").assertIsDisplayed()

        back()
        compose.onNodeWithText("Map screen").assertIsDisplayed()
        compose.onNodeWithText("List").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land")
    fun `Back ends a selection in the list before it closes the chat`() {
        show()
        compose.onNodeWithText("Select").performClick()
        compose.onNodeWithText("Open Maya").performClick()
        compose.onNodeWithText("Selecting").assertIsDisplayed()

        back()
        compose.onNodeWithText("Selecting").assertDoesNotExist()
        compose.onNodeWithText("Chat maya").assertIsDisplayed()

        back()
        compose.onNodeWithText("Nothing open").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land")
    fun `a screen left open keeps its list when its section is opened again`() {
        fun section(route: String) = compose.runOnIdle {
            nav.navigate(route) {
                popUpTo("map") { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
        show(start = "map")
        section("settings")
        compose.runOnIdle { nav.navigate("geofences") }
        compose.onNodeWithText("Beside SETTINGS").assertIsDisplayed()
        section("messages")
        compose.onNodeWithText("Beside MESSAGES").assertIsDisplayed()

        section("settings")
        compose.onNodeWithText("Geofences").assertIsDisplayed()
        compose.onNodeWithText("Beside SETTINGS").assertIsDisplayed()

        // From the map they belong to no list, wherever the user was before.
        section("map")
        compose.runOnIdle { nav.navigate("geofences") }
        compose.onNodeWithText("Beside", substring = true).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land")
    fun `the side menu marks the section and names each item once`() {
        val pressed = mutableListOf<Screen>()
        compose.setContent { SideMenu(ALL_NAV_SCREENS, Screen.Messages.route) { pressed += it } }
        compose.onNode(hasText("Messages") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("Settings") and hasClickAction()).performClick()
        assertEquals(listOf<Screen>(Screen.Settings), pressed)
    }

    private fun back() {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    /** The real frame and navigation around stand-ins for the screens, which need the whole app. */
    private fun show(start: String = "messages") = compose.setContent {
        nav = rememberNavController()
        val entry by nav.currentBackStackEntryAsState()
        AppFrame(
            bottomMenu = { Text("Bottom menu") },
            sideMenu = { SideMenu(ALL_NAV_SCREENS, null) {} },
            pane = rememberListPane(entry?.id, entry?.destination?.route),
            list = { pane ->
                var selecting by remember { mutableStateOf(false) }
                BackHandler(selecting) { selecting = false }
                androidx.compose.foundation.layout.Column {
                    Text("List")
                    Text("Beside $pane")
                    if (selecting) Text("Selecting")
                    TextButton({ selecting = true }) { Text("Select") }
                    TextButton({ nav.openBeside("messages", "chat/maya") }) { Text("Open Maya") }
                    TextButton({ nav.openBeside("messages", "chat/sam") }) { Text("Open Sam") }
                }
            }
        ) { modifier ->
            NavHost(nav, start, modifier) {
                composable("map") { Text("Map screen") }
                composable("messages") { Text("Nothing open") }
                composable("settings") { Text("No setting open") }
                composable("geofences") { Text("Geofences") }
                composable("chat/{peerId}") { Text("Chat ${it.arguments?.getString("peerId")}") }
            }
        }
    }
}

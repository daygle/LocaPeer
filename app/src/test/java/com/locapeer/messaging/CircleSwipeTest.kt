package com.locapeer.messaging

import android.app.Application
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.CircleEntity
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class CircleSwipeTest {
    @get:Rule
    val compose = createComposeRule()

    private val vm = Mockito.mock(MessagingViewModel::class.java)

    private lateinit var back: OnBackPressedDispatcher
    private var left = false

    private fun circle(id: String, name: String, archived: Boolean) = GroupConversationSummary(
        circle = CircleEntity(id = id, name = name, isArchived = archived), lastMessage = null, memberCount = 3, unread = 0
    )

    @Before
    fun showScreen() {
        Mockito.`when`(vm.conversations).thenReturn(MutableStateFlow(emptyList()))
        Mockito.`when`(vm.archivedConversations).thenReturn(MutableStateFlow(emptyList()))
        Mockito.`when`(vm.groupConversations).thenReturn(MutableStateFlow(listOf(circle("c1", "Family", false))))
        Mockito.`when`(vm.archivedGroupConversations).thenReturn(MutableStateFlow(listOf(circle("c2", "Old trip", true))))
        Mockito.`when`(vm.peers).thenReturn(MutableStateFlow(emptyList()))
        Mockito.`when`(vm.pinStyles).thenReturn(MutableStateFlow(emptyMap()))
        Mockito.`when`(vm.unreadCounts).thenReturn(MutableStateFlow(emptyMap()))
        Mockito.`when`(vm.chatsUnreadTotal).thenReturn(MutableStateFlow(0))
        Mockito.`when`(vm.circlesUnreadTotal).thenReturn(MutableStateFlow(0))
        Mockito.`when`(vm.searchQuery).thenReturn(MutableStateFlow(""))
        Mockito.`when`(vm.messageHits).thenReturn(MutableStateFlow(emptyList()))
        Mockito.`when`(vm.sortOrder).thenReturn(MutableStateFlow(SortOrder.DATE))
        Mockito.`when`(vm.mutedConversations).thenReturn(MutableStateFlow(emptySet()))
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            BackHandler { left = true }
            ConversationListScreen(onOpenChat = { _, _ -> }, vm = vm)
        }
    }

    @Test
    fun `Back ends a selection before it leaves the list`() {
        compose.onNodeWithText("Circles").performClick()
        compose.onNodeWithText("Family").performTouchInput { longClick() }
        compose.onNodeWithText("1 selected").assertExists()

        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithText("1 selected").assertDoesNotExist()
        assertEquals(false, left)

        compose.runOnIdle { back.onBackPressed() }
        assertEquals(true, left)
    }

    @Test
    fun `swiping a circle archives it, and never deletes it`() {
        compose.onNodeWithText("Circles").performClick()
        compose.onNodeWithText("Family").performTouchInput { swipeLeft(endX = left - 2000f) }
        compose.waitForIdle()
        compose.onNodeWithText("Delete", substring = true).assertDoesNotExist()
        Mockito.verify(vm, Mockito.never()).archiveCircle("c1", true)
        compose.onNodeWithText("Family").performTouchInput { swipeRight(endX = right + 2000f) }
        compose.waitForIdle()
        Mockito.verify(vm).archiveCircle("c1", true)
    }

    @Test
    fun `an archived circle is unarchived, by swipe or by a screen reader's action on the row`() {
        compose.onNodeWithText("Archived").performClick()
        // The clickable row itself carries the action, so a screen reader focuses one thing.
        val config = compose.onNodeWithText("Old trip").fetchSemanticsNode().config
        assertEquals(listOf("Unarchive"), config[SemanticsActions.CustomActions].map { it.label })
        assertEquals(true, SemanticsActions.OnClick in config)

        compose.onNodeWithText("Old trip").performTouchInput { swipeRight(endX = right + 2000f) }
        compose.waitForIdle()
        Mockito.verify(vm).archiveCircle("c2", false)
    }
}

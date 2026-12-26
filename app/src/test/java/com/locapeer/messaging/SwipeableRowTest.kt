package com.locapeer.messaging

import android.app.Application
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class SwipeableRowTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()

    private fun row(isArchived: Boolean, canDelete: Boolean): SemanticsNodeInteraction {
        compose.setContent {
            SwipeableRow(
                isArchived = isArchived,
                onArchive = { done += "archive" },
                onDelete = if (canDelete) ({ done += "delete" }) else null
            ) { actions ->
                Text("Row", Modifier.fillMaxWidth().height(64.dp).testTag("row").semantics { customActions = actions })
            }
        }
        return compose.onNodeWithTag("row")
    }

    private fun SemanticsNodeInteraction.swipe(right: Boolean) {
        performTouchInput { if (right) swipeRight() else swipeLeft() }
        compose.waitForIdle()
    }

    private fun SemanticsNodeInteraction.actions(): List<CustomAccessibilityAction> =
        fetchSemanticsNode().config[SemanticsActions.CustomActions]

    @Test
    fun `a chat is archived one way and deleted the other, more than once`() {
        val row = row(isArchived = false, canDelete = true)
        row.swipe(right = true)
        row.swipe(right = false)
        row.swipe(right = true)
        assertEquals(listOf("archive", "delete", "archive"), done)
        assertEquals(listOf("Archive", "Delete"), row.actions().map { it.label })
    }

    @Test
    fun `a circle is only archived`() {
        val row = row(isArchived = false, canDelete = false)
        row.swipe(right = false)
        assertEquals(emptyList<String>(), done)
        row.swipe(right = true)
        assertEquals(listOf("archive"), done)
    }

    @Test
    fun `screen readers are offered to unarchive an archived row`() {
        val action = row(isArchived = true, canDelete = false).actions().single()
        assertEquals("Unarchive", action.label)
        compose.runOnUiThread { action.action() }
        assertEquals(listOf("archive"), done)
    }
}

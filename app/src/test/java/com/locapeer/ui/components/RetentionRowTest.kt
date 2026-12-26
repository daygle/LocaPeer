package com.locapeer.ui.components

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi", application = Application::class, sdk = [35])
class RetentionRowTest {

    @get:Rule
    val compose = createComposeRule()

    private var stored by mutableIntStateOf(0)
    private var cleared = 0

    @Test fun `every step to the left keeps data for less time`() {
        RETENTION_OPTIONS.zipWithNext().forEach { (shorter, longer) ->
            assertTrue(shortensRetention(from = longer, to = shorter))
            assertFalse(shortensRetention(from = shorter, to = longer))
        }
        assertFalse(shortensRetention(from = 0, to = 0))
        assertFalse(shortensRetention(from = 30, to = 30))
    }

    @Test fun `a restored value that is no choice never stands on forever`() {
        assertEquals(RETENTION_OPTIONS.indexOf(90), retentionIndex(60))
        assertEquals(RETENTION_OPTIONS.indexOf(90), retentionIndex(3_650))
        assertEquals(RETENTION_OPTIONS.lastIndex, retentionIndex(0))
        RETENTION_OPTIONS.forEach { assertEquals(it, RETENTION_OPTIONS[retentionIndex(it)]) }
    }

    @Test fun `a longer retention is stored at once`() {
        show(stored = 7)
        moveTo(90)
        assertEquals(90, stored)
        compose.onAllNodesWithText("Cancel").assertCountEquals(0)
    }

    @Test fun `a shorter retention is stored only once confirmed`() {
        show(stored = 0)
        moveTo(7)
        assertEquals(0, stored)
        compose.onNodeWithText("Keep for: 7 days\n\nAnything older", substring = true).assertExists()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals(7, stored)
        slider().assert(hasState("7 days"))
    }

    @Test fun `turning a shorter retention down puts the slider back`() {
        show(stored = 0)
        moveTo(1)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, stored)
        slider().assert(hasState("Forever"))
        compose.onNodeWithText("Keep for: Forever").assertExists()
        // The same move asks again.
        moveTo(1)
        compose.onNodeWithText("Cancel").assertExists()
    }

    @Test fun `a restored value that is no choice is shown as it is`() {
        show(stored = 60)
        slider().assert(hasState("60 days"))
    }

    @Test fun `clearing asks first`() {
        show(stored = 7)
        compose.onNodeWithText("Clear All").performClick()
        assertEquals(0, cleared)
        compose.onNodeWithText("Everything goes.").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, cleared)
        compose.onNodeWithText("Clear All").performClick()
        compose.onNodeWithText("Delete").performClick()
        assertEquals(1, cleared)
        compose.onAllNodesWithText("Everything goes.").assertCountEquals(0)
    }

    private fun slider() = compose.onNodeWithContentDescription("Messages")

    private fun hasState(value: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

    private fun moveTo(days: Int) {
        slider().performSemanticsAction(SemanticsActions.SetProgress) {
            val _ = it(RETENTION_OPTIONS.indexOf(days).toFloat())
        }
        compose.waitForIdle()
    }

    private fun show(stored: Int) {
        this.stored = stored
        compose.setContent {
            LocaPeerTheme(dynamicColor = false) {
                RetentionRow(
                    title = "Messages",
                    subtitle = "How long",
                    selected = this.stored,
                    onSelected = { this.stored = it },
                    clearLabel = "Clear All",
                    clearTitle = "Clear?",
                    clearMessage = "Everything goes.",
                    onClear = { cleared++ }
                )
            }
        }
    }
}

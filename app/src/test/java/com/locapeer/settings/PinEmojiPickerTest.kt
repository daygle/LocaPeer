package com.locapeer.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class PinEmojiPickerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an emoji can be picked, typed and taken off again`() {
        var emoji by mutableStateOf("")
        compose.setContent { LocaPeerTheme(dynamicColor = false) { PinEmojiPicker(emoji) { emoji = it } } }
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).assertCountEquals(24)
        compose.onNodeWithContentDescription("None").assertIsSelected().assertHeightIsAtLeast(48.dp)

        compose.onNodeWithText("🐶").performClick()
        assertEquals("🐶", emoji)
        compose.onNodeWithText("🐶").assertIsSelected()

        val other = compose.onNode(hasSetTextAction())
        other.performTextInput("a🦖")
        assertEquals("🦖", emoji)
        other.performTextInput("🐙")
        assertEquals("🐙", emoji)
        other.performTextInput("x")
        assertEquals("🐙", emoji)

        // One of the choices is marked there instead of standing in the box.
        other.performTextInput("⭐")
        assertEquals("⭐", emoji)
        compose.onNodeWithText("⭐").assertIsSelected()
        other.assert(hasText("⭐").not())
        other.performTextInput("🦖")

        other.performTextClearance()
        assertEquals("", emoji)
        compose.onNodeWithContentDescription("None").assertIsSelected()
    }
}

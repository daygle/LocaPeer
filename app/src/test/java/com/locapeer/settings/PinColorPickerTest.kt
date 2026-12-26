package com.locapeer.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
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
class PinColorPickerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `each pin colour says its own name, is big enough to press and can be chosen`() {
        var color by mutableStateOf("#1976D2")
        compose.setContent { LocaPeerTheme(dynamicColor = false) { PinColorPicker(color) { color = it } } }
        val dots = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).fetchSemanticsNodes()
        assertEquals(12, dots.map { it.config.getOrNull(SemanticsProperties.ContentDescription) }.distinct().size)

        compose.onNodeWithContentDescription("Blue").assertIsSelected()
        compose.onNodeWithContentDescription("Yellow").assertIsNotSelected().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals("#F9A825", color)
        compose.onNodeWithContentDescription("Yellow").assertIsSelected()
        compose.onNodeWithContentDescription("Blue").assertIsNotSelected()
    }
}

package com.locapeer.geofence

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class GeofenceColorPickerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `each colour says its name and one is chosen at a time`() {
        var color by mutableStateOf(GeofenceColor.DEFAULT)
        compose.setContent { LocaPeerTheme(dynamicColor = false) { GeofenceColorPicker(color) { color = it } } }
        compose.onNodeWithContentDescription("Purple").assertIsSelected()
        compose.onNodeWithContentDescription("Green").assertIsNotSelected().performClick()
        assertEquals(GeofenceColor.GREEN, color)
        compose.onNodeWithContentDescription("Green").assertIsSelected()
        compose.onNodeWithContentDescription("Purple").assertIsNotSelected()
    }
}

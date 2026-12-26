package com.locapeer.map

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapCompassTest {
    @get:Rule
    val compose = createComposeRule()

    private fun Bitmap.redAt(x: Int, y: Int) =
        getPixel(x, y).let { Color.red(it) > 180 && Color.green(it) < 100 }

    @Test
    fun `the needle points to north on the map, and a press asks for north`() {
        var bearing by mutableDoubleStateOf(0.0)
        var tilt by mutableDoubleStateOf(0.0)
        var presses = 0
        compose.setContent { Box { MapCompass(bearing = { bearing }, tilt = { tilt }, onClick = { presses++ }) } }
        val compass = compose.onNodeWithContentDescription("Turn map to north")
        // The compass is 48 pixels wide; these points are on the needle, 9 from the middle.
        val facingNorth = compass.captureToImage().asAndroidBitmap()
        assertTrue(facingNorth.redAt(24, 15))
        assertFalse(facingNorth.redAt(15, 24))

        // With east at the top of the map, north is to the left.
        bearing = 90.0
        compose.waitForIdle()
        val facingEast = compass.captureToImage().asAndroidBitmap()
        assertTrue(facingEast.redAt(15, 24))
        assertFalse(facingEast.redAt(24, 15))

        // Leaning back, the needle is shorter from top to bottom and as long from side to side.
        bearing = 0.0
        tilt = 50.0
        compose.waitForIdle()
        val leaning = compass.captureToImage().asAndroidBitmap()
        assertTrue(facingNorth.redAt(24, 9))
        assertFalse(leaning.redAt(24, 9))
        assertTrue(leaning.redAt(24, 17))

        compass.performClick()
        assertEquals(1, presses)
    }

    @Test
    fun `the button says which view a press gives, once, beside the compass`() {
        var tilted by mutableStateOf(false)
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                MapCompass(bearing = { 0.0 }, tilt = { 0.0 }, onClick = {})
                MapTiltButton(tilted = tilted, onClick = { tilted = !tilted })
            }
        }
        val compass = compose.onNodeWithContentDescription("Turn map to north").getBoundsInRoot()
        val button = compose.onNodeWithContentDescription("3D view")
        assertTrue(button.getBoundsInRoot().right < compass.left)
        // The letters are not read out as well.
        compose.onNodeWithText("3D").assertDoesNotExist()
        button.performClick()
        compose.onNodeWithContentDescription("2D view").performClick()
        compose.onNodeWithContentDescription("3D view").assertExists()
    }
}

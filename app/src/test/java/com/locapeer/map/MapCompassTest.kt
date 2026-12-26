package com.locapeer.map

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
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

    @Test
    fun `the controls move down below a warning`() {
        var below by mutableStateOf(0.dp)
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                MapCompass(bearing = { 0.0 }, tilt = { 0.0 }, below = below, onClick = {})
                MapTiltButton(tilted = false, below = below, onClick = {})
            }
        }
        val controls = listOf("Turn map to north", "3D view").map { compose.onNodeWithContentDescription(it) }
        controls.forEach { assertEquals(16.dp, it.getBoundsInRoot().top) }
        below = 120.dp
        compose.waitForIdle()
        controls.forEach { assertEquals(136.dp, it.getBoundsInRoot().top) }
    }

    @Test
    fun `the round buttons never reach the compass, whatever the shape of the map`() {
        var size by mutableStateOf(DpSize(360.dp, 560.dp))
        var below by mutableStateOf(0.dp)
        compose.setContent {
            Box(Modifier.requiredSize(size)) {
                MapCompass(bearing = { 0.0 }, tilt = { 0.0 }, below = below, onClick = {})
                MapButtons(controlsBelow = below) {
                    repeat(4) { Box(Modifier.size(56.dp).testTag("button")) }
                }
            }
        }
        // An upright phone, one on its side, half of a split screen, and each with a warning.
        for ((shape, columns) in listOf(DpSize(360.dp, 560.dp) to 1, DpSize(720.dp, 280.dp) to 4, DpSize(360.dp, 300.dp) to 2)) {
            size = shape
            below = 0.dp
            compose.waitForIdle()
            val buttons = compose.onAllNodesWithTag("button")
            val bounds = (0..3).map { buttons[it].getBoundsInRoot() }
            assertEquals("$shape", columns, bounds.map { it.left }.distinct().size)
            assertEquals("$shape", 4, bounds.map { it.left to it.top }.distinct().size)
            // The scale bar ends 100 dp down, under the compass.
            assertTrue("$shape", bounds.minOf { it.top } >= compose.onNodeWithContentDescription("Turn map to north").getBoundsInRoot().bottom + 36.dp)
        }
        size = DpSize(360.dp, 480.dp)
        below = 0.dp
        compose.waitForIdle()
        assertEquals(1, (0..3).map { compose.onAllNodesWithTag("button")[it].getBoundsInRoot().left }.distinct().size)
        below = 120.dp
        compose.waitForIdle()
        assertEquals(2, (0..3).map { compose.onAllNodesWithTag("button")[it].getBoundsInRoot().left }.distinct().size)
    }

    @Test
    @Config(qualifiers = "w720dp-h280dp-land")
    fun `under a warning on a phone on its side the round buttons go beside the compass`() {
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                MapScaleBar(camera = { 51.5 to 14.0 }, isDark = false, below = 130.dp)
                MapTiltButton(tilted = false, below = 130.dp, onClick = {})
                MapButtons(controlsBelow = 130.dp) {
                    repeat(4) { Box(Modifier.size(56.dp).testTag("button")) }
                }
            }
        }
        val buttons = (0..3).map { compose.onAllNodesWithTag("button")[it].getBoundsInRoot() }
        assertEquals(1, buttons.map { it.top }.distinct().size)
        val controls = listOf(
            compose.onNodeWithContentDescription("3D view"),
            compose.onNodeWithText("200 m"),
        ).map { it.getBoundsInRoot() }
        assertTrue(buttons.maxOf { it.right } < controls.minOf { it.left })
        // The other end stays free for the connection status.
        assertTrue(buttons.minOf { it.left } >= 240.dp)
    }
}

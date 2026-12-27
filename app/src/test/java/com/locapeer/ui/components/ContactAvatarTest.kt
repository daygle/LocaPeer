package com.locapeer.ui.components

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.map.PinStyle
import com.locapeer.map.contactColor
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContactAvatarTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the circle has the chosen colour, made opaque, or else the one the map gives the name`() {
        compose.setContent {
            Column {
                ContactAvatar("Ann", PinStyle("#303F9F"))
                ContactAvatar("Bob", null)
                ContactAvatar("Cleo", PinStyle("#00F9A825"))
            }
        }
        val screen = compose.onRoot().captureToImage().asAndroidBitmap()
        // The circles are 48 pixels high, one below the other; this point is left of the initial.
        fun circle(row: Int) = screen.getPixel(6, 48 * row + 24)
        assertEquals(0xFF303F9F.toInt(), circle(0))
        assertEquals(contactColor("Bob", ""), circle(1))
        assertEquals(0xFFF9A825.toInt(), circle(2))
    }
}

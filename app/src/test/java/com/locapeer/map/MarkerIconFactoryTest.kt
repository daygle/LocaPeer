package com.locapeer.map

import android.app.Application
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The heading arrow used to be baked into the pin bitmap, so every bearing change produced a new
 * bitmap: the cache churned, and LocaMap (which keys map images by bitmap identity) re-uploaded
 * the pin texture each time. The arrow is now a separate rotated symbol, so the pin bitmap for a
 * contact must be stable and the arrow must be its own cached icon.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class MarkerIconFactoryTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a pin bitmap is reused for the same contact`() {
        val first = MarkerIconFactory.create(context, "Ada", false, false, "#E53935").bitmap
        val second = MarkerIconFactory.create(context, "Ada", false, false, "#E53935").bitmap
        // Same object, so the map keeps the same image and texture as the contact moves.
        assertSame(first, second)
    }

    @Test
    fun `the pin bitmap carries no heading`() {
        // Nothing in create() takes a bearing any more: the same contact always maps to the same
        // cached bitmap, whatever direction they are moving in.
        val pin = MarkerIconFactory.create(context, "Ada", false, false, "#E53935").bitmap
        val again = MarkerIconFactory.create(context, "Ada", false, false, "#E53935").bitmap
        assertSame(pin, again)
        // A different contact still gets its own bitmap.
        val other = MarkerIconFactory.create(context, "Bob", false, false, "#E53935").bitmap
        assertNotSame(pin, other)
    }

    @Test
    fun `the arrow rotates about the ring centre`() {
        val density = context.resources.displayMetrics.density
        val geometry = MarkerIconFactory.arrowGeometry(density)
        val radius = density * 48f / 2f - 2f
        // The rotation centre is the ring's centre, which sits above the pin's bottom-centre
        // anchor by the radius plus the tail drop plus the bitmap's bottom padding.
        assertEquals(
            (radius + density * 9f + density * 2f).toDouble(),
            geometry.offsetY.toDouble(),
            0.01
        )
        // The square canvas is centred on that point and reaches past the ring by the arrow.
        assertEquals(
            (2f * (radius + density * 9f + density * 2f)).toInt(),
            geometry.canvasPx
        )
    }

    @Test
    fun `arrow bitmaps are cached per colour`() {
        val red = MarkerIconFactory.directionArrow(context, "Ada", "#E53935", false, false)
        val redAgain = MarkerIconFactory.directionArrow(context, "Ada", "#E53935", false, false)
        val blue = MarkerIconFactory.directionArrow(context, "Ada", "#1976D2", false, false)
        assertSame(red.icon, redAgain.icon)
        assertNotSame(red.icon, blue.icon)
        assertEquals(red.offsetY.toDouble(), blue.offsetY.toDouble(), 0.01)
    }
}

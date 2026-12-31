package com.locapeer.map

import android.app.Application
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The heading arrow used to be baked into the pin bitmap, so every bearing change produced a new
 * bitmap: the cache churned, and LocaMap (which keys map images by bitmap identity) re-uploaded
 * the pin texture each time. The arrow is now a separate rotated symbol, so the pin bitmap for a
 * contact must be stable and the arrow must be its own cached icon.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkerIconFactoryTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a pin bitmap is reused for the same contact`() {
        val first = MarkerIconFactory.create(context, "Ada", false, false, PinStyle("#E53935")).bitmap
        val second = MarkerIconFactory.create(context, "Ada", false, false, PinStyle("#E53935")).bitmap
        // Same object, so the map keeps the same image and texture as the contact moves.
        assertSame(first, second)
    }

    @Test
    fun `the pin bitmap carries no heading`() {
        // Nothing in create() takes a bearing any more: the same contact always maps to the same
        // cached bitmap, whatever direction they are moving in.
        val pin = MarkerIconFactory.create(context, "Ada", false, false, PinStyle("#E53935")).bitmap
        val again = MarkerIconFactory.create(context, "Ada", false, false, PinStyle("#E53935")).bitmap
        assertSame(pin, again)
        // A different contact still gets its own bitmap.
        val other = MarkerIconFactory.create(context, "Bob", false, false, PinStyle("#E53935")).bitmap
        assertNotSame(pin, other)
    }

    @Test
    fun `an emoji changes the pin, except during an SOS`() {
        fun pin(emoji: String, isSos: Boolean) =
            MarkerIconFactory.create(context, "Ada", false, isSos, PinStyle("#E53935", emoji)).bitmap
        assertNotSame(pin("", isSos = false), pin("🐶", isSos = false))
        assertSame(pin("", isSos = true), pin("🐶", isSos = true))
    }

    @Test
    fun `an emoji stands in for the initial if this phone can draw it`() {
        assertEquals("🐶", pinSymbol("Ada", "🐶"))
        assertEquals("A", pinSymbol("Ada", ""))
        assertEquals("A", pinSymbol("Ada", "\uDBFF\uDFFD"))
    }

    @Test
    fun `the arrow rotates about the ring centre`() {
        for (density in listOf(1f, 2f, 2.625f, 3f, 4f)) {
            val geometry = MarkerIconFactory.arrowGeometry(density)
            val radius = (density * 48f).toInt() / 2f - 2f
            // Up from the pin's bottom edge, past its tail, to the middle of the ring.
            assertEquals(-(radius + density * 11f), geometry.offsetY * density, 0.01f)
            // Room for the arrow's tip and its outline, whichever way it points.
            assertEquals((2f * (radius + density * 20f)).toInt(), geometry.canvasPx)
        }
    }

    @Test
    fun `arrow bitmaps are cached per colour`() {
        val red = MarkerIconFactory.directionArrow(context, "Ada", "#E53935", false, false)
        val redAgain = MarkerIconFactory.directionArrow(context, "Bob", "#E53935", false, false)
        val blue = MarkerIconFactory.directionArrow(context, "Ada", "#1976D2", false, false)
        assertSame(red, redAgain)
        assertNotSame(red, blue)
    }

    @Test
    fun `a contact has the colour they chose, or one from their name`() {
        assertEquals(0xFF123456.toInt(), contactColor("Ada", "#123456"))
        assertEquals(contactColor("Ada", ""), contactColor("Ada", "not a colour"))
        val byName = listOf("Ada", "Bob", "Cleo", "Dan").map { contactColor(it, "") }
        assertTrue(byName.toSet().size > 1)
    }

    @Test
    fun `labels that differ only in where the dash falls are kept apart`() {
        fun label(title: String, contact: String) = MarkerIconFactory.createGeofenceLabel(context, title, contact, 0).bitmap
        assertNotSame(label("Home-Alex", "Sam"), label("Home", "Alex-Sam"))
        assertSame(label("Home", "Alex-Sam"), label("Home", "Alex-Sam"))
    }

    @Test
    fun `a fixed start on the equator or the prime meridian counts as set`() {
        assertTrue(isMapPointSet(0.0, 9.45) && isMapPointSet(51.48, 0.0))
        assertEquals(false, isMapPointSet(0.0, 0.0))
    }
}

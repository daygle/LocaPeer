package com.locapeer.messaging

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class MediaOrientationTest {
    @Test
    fun allEightExifOrientationsTransformBothAxes() {
        // An asymmetric vector distinguishes every rotation and reflection.
        val expected = listOf(
            2f to 3f, -2f to 3f, -2f to -3f, 2f to -3f,
            3f to 2f, -3f to 2f, -3f to -2f, 3f to -2f
        )
        expected.forEachIndexed { index, (x, y) ->
            val point = floatArrayOf(2f, 3f)
            MediaUtils.orientationMatrix(index + 1).mapPoints(point)
            assertArrayEquals("EXIF ${index + 1}", floatArrayOf(x, y), point, 0.001f)
        }
    }
}

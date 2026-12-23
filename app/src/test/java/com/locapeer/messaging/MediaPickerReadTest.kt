package com.locapeer.messaging

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaPickerReadTest {
    @Test fun validImageSurvivesBoundsProbeAndCompression() {
        val app = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("picked", ".png", app.cacheDir)
        try {
            val bitmap = createBitmap(32, 16)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val encoded = MediaUtils.compressImageToBase64(app, Uri.fromFile(file))
            assertFalse(encoded.isNullOrEmpty())
        } finally {
            file.delete()
        }
    }

    @Test fun aPhotoThatCompressesBadlyIsMadeSmallerInsteadOfRefused() {
        val app = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("noise", ".png", app.cacheDir)
        try {
            val random = java.util.Random(1)
            val side = 1200
            val noise = IntArray(side * side) { random.nextInt() or (0xFF shl 24) }
            val bitmap = Bitmap.createBitmap(noise, side, side, Bitmap.Config.ARGB_8888)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val encoded = MediaUtils.compressImageToBase64(app, Uri.fromFile(file))
            assertFalse(encoded.isNullOrEmpty())
            assertTrue(MediaUtils.approxDecodedSize(encoded!!) <= MediaUtils.MAX_IMAGE_BYTES)
        } finally {
            file.delete()
        }
    }

    @Test fun stalledOrBrokenStreamsNeverSendPartialFiles() {
        val stalled = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (available() == 0) 0 else super.read(b, off, len)
        }
        val broken = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun close() = throw IOException("close failed")
        }
        for (stream in listOf(stalled, broken, ByteArrayInputStream(byteArrayOf()))) {
            assertEquals(MediaUtils.FileReadResult.Error, MediaUtils.readAttachment(stream, "x", "text/plain"))
        }
    }
}

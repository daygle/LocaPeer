package com.locapeer.onboarding

import android.app.Application
import android.content.ClipDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The backup step copies the private key. A plain clip shows the key in the Android 13+
 * clipboard preview, so the clip must carry the sensitive flag.
 */
@RunWith(AndroidJUnit4::class)
// Bare Application: the real one opens SQLCipher, whose native library doesn't load on the JVM.
@Config(application = Application::class, sdk = [35])
class PrivateKeyClipTest {

    @Test
    fun `the copied key is marked sensitive and keeps its text`() {
        val key = "ab".repeat(32)
        val clip = privateKeyClipData(key)
        assertEquals(key, clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
    }
}

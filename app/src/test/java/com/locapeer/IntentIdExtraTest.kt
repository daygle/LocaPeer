package com.locapeer

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class IntentIdExtraTest {
    @Test fun `an id of normal length is taken and an oversized one ignored`() {
        val key = "ab".repeat(32)
        assertEquals(key, Intent().putExtra("openChat", key).idExtra("openChat"))
        assertNull(Intent().putExtra("openChat", "a".repeat(100_000)).idExtra("openChat"))
        assertNull(Intent().idExtra("openChat"))
    }
}

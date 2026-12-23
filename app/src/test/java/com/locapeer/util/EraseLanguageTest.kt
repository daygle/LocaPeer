package com.locapeer.util

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class EraseLanguageTest {
    @Test fun `the erased language is not used by the next start`() {
        val app = RuntimeEnvironment.getApplication()
        AppLocale.attach(app)
        AppLocale.remember("de")
        assertEquals("de", AppLocale.selectedTag())
        AppLocale.eraseStored(app)
        AppLocale.attach(app) // what a new process does
        assertEquals("", AppLocale.selectedTag())
    }
}

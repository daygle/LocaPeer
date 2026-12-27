package com.locapeer.util

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "notnight")
class AppLocaleTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun forget() {
        AppLocale.eraseStored(context)
        AppLocale.attach(context) // drops the language it still holds, or later tests run in French
    }

    @Test
    fun `a context in the app's language still follows the device into dark mode`() {
        AppLocale.attach(context)
        AppLocale.remember("fr")
        val wrapped = AppLocale.wrap(context)
        assertEquals(Configuration.UI_MODE_NIGHT_NO, wrapped.night())

        RuntimeEnvironment.setQualifiers("+night")

        assertEquals(Configuration.UI_MODE_NIGHT_YES, wrapped.night())
        assertEquals(Locale.FRENCH, wrapped.resources.configuration.locales[0])
    }

    @Test
    fun `a context in the app's language still follows the device's text size`() {
        AppLocale.attach(context)
        AppLocale.remember("fr")
        val wrapped = AppLocale.wrap(context)

        RuntimeEnvironment.setFontScale(1.5f)

        assertEquals(1.5f, wrapped.resources.configuration.fontScale)
    }

    private fun Context.night() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
}

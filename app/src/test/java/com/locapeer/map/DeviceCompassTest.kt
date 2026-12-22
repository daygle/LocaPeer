package com.locapeer.map

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorBuilder

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class DeviceCompassTest {
    @get:Rule
    val compose = createComposeRule()

    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    @Test
    fun `the sensor is read only while the screen is visible`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sensors = shadowOf(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
        sensors.addSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_ROTATION_VECTOR).build())
        val owner = Owner()
        fun moveTo(state: Lifecycle.State) {
            compose.runOnUiThread { owner.lifecycle.currentState = state }
            compose.waitForIdle()
        }
        moveTo(Lifecycle.State.RESUMED)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) { Box { DeviceCompass() } }
        }
        compose.waitForIdle()
        assertTrue(sensors.listeners.isNotEmpty())

        // App in the background, map still composed.
        moveTo(Lifecycle.State.CREATED)
        assertFalse(sensors.listeners.isNotEmpty())

        moveTo(Lifecycle.State.RESUMED)
        assertTrue(sensors.listeners.isNotEmpty())
    }
}

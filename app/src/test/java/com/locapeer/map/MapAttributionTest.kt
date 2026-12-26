package com.locapeer.map

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.ui.components.RelayStatusChip
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapAttributionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the connection pill never covers the map credit, whatever the text size`() {
        var fontScale by mutableFloatStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                LocaPeerTheme(dynamicColor = false) {
                    Box(Modifier.fillMaxSize()) {
                        MapAttribution(isDark = false)
                        RelayStatusChip(
                            relayStatus = mapOf("wss://relay.example" to true),
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(bottom = mapAttributionClearance())
                                .testTag("pill")
                        )
                    }
                }
            }
        }
        for (scale in listOf(1f, 1.3f, 2f)) {
            fontScale = scale
            compose.waitForIdle()
            val credit = compose.onNodeWithText("OpenStreetMap", substring = true).getUnclippedBoundsInRoot()
            val pill = compose.onNodeWithTag("pill").getUnclippedBoundsInRoot()
            assertTrue("text size $scale: pill ends at ${pill.bottom}, credit starts at ${credit.top}", pill.bottom < credit.top)
        }
    }
}

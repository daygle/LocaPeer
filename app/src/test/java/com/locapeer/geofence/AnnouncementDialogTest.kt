package com.locapeer.geofence

import android.app.Application
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w360dp-h900dp-xhdpi")
class AnnouncementDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private val home = GeofenceEntity("home", "Home", 0.0, 0.0, 150)
    private val contacts = listOf("Alice", "Bob").map { PeerEntity(it, it, it, "", PeerEntity.ROLE_NONE) }
    private var saved: Triple<Set<String>, String, String>? = null

    private fun show(existing: List<GeofenceAnnouncementEntity> = emptyList()) = compose.setContent {
        LocaPeerTheme(dynamicColor = false) {
            AnnouncementDialog(home, existing, contacts, onDismiss = {}) { who, trigger, rules ->
                saved = Triple(who, trigger, rules)
            }
        }
    }

    @Test
    fun `nobody is chosen until the user picks someone`() {
        show()
        // The name the contacts will see is spelled out.
        compose.onNodeWithText("\"Home\"", substring = true).assertExists()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Bob").performClick()
        compose.onNodeWithText("Both").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        assertEquals(Triple(setOf("Bob"), "BOTH", "[]"), saved)
    }

    @Test
    fun `clearing the last contact can be saved`() {
        show(listOf(GeofenceAnnouncementEntity("home", "Alice", "EXIT")))
        compose.onNodeWithText("Alice").performClick()
        compose.onNodeWithText("Save").performClick()
        assertEquals(Triple(emptySet<String>(), "EXIT", "[]"), saved)
    }
}

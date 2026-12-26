package com.locapeer.geofence

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import android.app.Application
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.dao.AssignmentWithArea
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Saving an alert for an area that already has one would silently replace that one. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w360dp-h900dp-xhdpi")
class AssignmentDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private val areas = listOf("Home", "School", "Work").map { GeofenceEntity(it, it, 0.0, 0.0, 150) }
    private var saved: String? = null
    private var savedReportAtStart: Boolean? = null

    private fun show(existing: AssignmentWithArea?, taken: Set<String>) = compose.setContent {
        LocaPeerTheme(dynamicColor = false) {
            AssignmentDialog(existing, areas, taken, onDismiss = {}) { area, _, _, reportAtStart ->
                saved = area
                savedReportAtStart = reportAtStart
            }
        }
    }

    @Test
    fun `an edited alert can not move to an area that has another one`() {
        show(AssignmentWithArea("a1", "Home", "Home", 0.0, 0.0, 150, "ENTER", true, "[]"), taken = setOf("School"))
        compose.onNodeWithText("School").assertIsNotEnabled().performClick()
        compose.onNodeWithText("Save").performClick()
        assertEquals("Home", saved)
        compose.onNodeWithText("Work").performClick()
        compose.onNodeWithText("Save").performClick()
        assertEquals("Work", saved)
    }

    @Test
    fun `a new alert starts with a free area, if there is one`() {
        show(null, taken = setOf("Home"))
        compose.onNodeWithText("Assign").performClick()
        assertEquals("School", saved)
    }

    @Test
    fun `with every area taken there is nothing to assign`() {
        show(null, taken = areas.mapTo(HashSet()) { it.id })
        compose.onNodeWithText("Assign").assertIsNotEnabled()
    }

    @Test
    fun `the switch for someone already there needs a schedule and an alert for entering`() {
        val label = "Tell me if they're already there"
        val rules = """[{"id":"r1","startMinute":540,"endMinute":1020}]"""
        show(AssignmentWithArea("a1", "Home", "Home", 0.0, 0.0, 150, "ENTER", true, rules), taken = emptySet())
        compose.onNodeWithText(label).performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Save").performClick()
        assertEquals(true, savedReportAtStart)
        compose.onNodeWithText("Exit").performScrollTo().performClick()
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.onNodeWithText("Enter").performClick()
        compose.onNodeWithContentDescription("Delete rule").performScrollTo().performClick()
        compose.onNodeWithText(label).assertDoesNotExist()
    }
}

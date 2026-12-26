package com.locapeer.notifications

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.NotificationRecordEntity
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi", application = Application::class, sdk = [35])
class NotificationHistoryScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private var cleared = 0

    private fun show(records: List<NotificationRecordEntity>?) = compose.setContent {
        LocaPeerTheme(dynamicColor = false) {
            NotificationHistoryContent(records, onNavigateBack = {}, onClear = { cleared++ })
        }
    }

    @Test fun `each alert shows its text, date and time, and clearing asks first`() {
        val at = LocalDateTime.of(2026, 12, 24, 15, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        show(listOf(NotificationRecordEntity(1, at, "Alex is nearby", "500 m from you", "alex")))
        compose.onNodeWithText("Alex is nearby").assertExists()
        compose.onNodeWithText("500 m from you").assertExists()
        compose.onNodeWithText("24 Dec 2026", substring = true).assertExists()
        compose.onNodeWithText("05", substring = true).assertExists()

        compose.onNodeWithContentDescription("Delete").performClick()
        assertEquals(0, cleared)
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        assertEquals(1, cleared)
    }

    @Test fun `an empty history says so and has nothing to clear`() {
        show(emptyList())
        compose.onNodeWithText("No notifications yet").assertExists()
        compose.onAllNodesWithContentDescription("Delete").assertCountEquals(0)
    }

    @Test fun `nothing is claimed while it is being read`() {
        show(null)
        compose.onAllNodesWithText("No notifications yet").assertCountEquals(0)
    }
}

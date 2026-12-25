package com.locapeer.support

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi", application = Application::class, sdk = [35])
class SupportScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val small = Tip("tip_small", "$2.00")
    private val large = Tip("tip_large", "$10.00")

    @Test fun `each tip is a button showing its price`() {
        val given = mutableListOf<Tip>()
        show(TipState(tips = listOf(small, large), notice = TipNotice.THANKS), onTip = given::add)
        compose.onNodeWithText("Thank you for supporting LocaPeer!").assertExists()
        compose.onNodeWithText("$10.00").performScrollTo().performClick()
        assertEquals(listOf(large), given)
        compose.onAllNodesWithText("Try Again").assertCountEquals(0)
    }

    @Test fun `no tips offers another try`() {
        var retries = 0
        show(TipState(), onRetry = { retries++ })
        compose.onNodeWithText("Try Again").performScrollTo().performClick()
        assertEquals(1, retries)
    }

    @Test fun `loading shows neither tips nor an error`() {
        show(TipState(loading = true))
        compose.onAllNodesWithText("Try Again").assertCountEquals(0)
    }

    private fun show(state: TipState, onTip: (Tip) -> Unit = {}, onRetry: () -> Unit = {}) {
        compose.setContent {
            LocaPeerTheme(dynamicColor = false) {
                SupportContent(state, onNavigateBack = {}, onTip = onTip, onRetry = onRetry)
            }
        }
    }
}

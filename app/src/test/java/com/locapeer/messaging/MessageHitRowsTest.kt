package com.locapeer.messaging

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.MessageEntity
import com.locapeer.ui.theme.LocaPeerTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class MessageHitRowsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a shared location found by a search reads as one, not as its link`() {
        val link = "https://www.openstreetmap.org/?mlat=51.5&mlon=-0.12#map=16/51.5/-0.12"
        fun hit(id: String, content: String, isMine: Boolean = false) =
            MessageHit(message(id, content, isMine), "Name $id", isCircle = false, isArchived = false)
        val hits = listOf(
            hit("a", link),
            hit("b", "My current location: $link", isMine = true),
            hit("c", "By the open fountain $link"),
            hit("d", "The shop is open")
        )
        compose.setContent {
            LocaPeerTheme(dynamicColor = false) { LazyColumn { messageHitRows(hits, "open") {} } }
        }
        listOf("📍 Location", "You: 📍 Location", "By the open fountain", "The shop is open")
            .forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }

    private fun message(id: String, content: String, isMine: Boolean) =
        MessageEntity(id = id, peerId = "p", senderPublicKeyHex = "p", content = content, timestamp = 1_000L, isMine = isMine)
}

package com.locapeer.messaging

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.room.Room
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.util.AppNotifications
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MessageNotifierTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private lateinit var db: AppDatabase
    private lateinit var prefs: AppPreferences
    private lateinit var notifier: MessageNotifier

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        prefs = AppPreferences(app)
        AppNotifications.ensureChannels(app)
        notifier = MessageNotifier(app, db.messageDao(), db.peerDao(), db.circleDao(), prefs, manager)
        runBlocking {
            db.peerDao().upsertPeer(
                PeerEntity(deviceId = "alice", displayName = "Alice", publicKeyHex = "alice", relayUrl = "", locationRole = "NONE")
            )
        }
    }

    @After fun tearDown() = db.close()

    private suspend fun receive(id: String, text: String, time: Long) = db.messageDao().insert(
        MessageEntity(id = id, peerId = "alice", senderPublicKeyHex = "alice", content = text, timestamp = time, isMine = false)
    )

    private fun shown(): Notification? = manager.activeNotifications.firstOrNull { it.tag == "alice" }?.notification

    private fun texts() = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown()!!)!!
        .messages.map { it.text.toString() }

    @Test fun `unread messages show together, and deleting them clears the notification`() = runBlocking {
        receive("a", "one", 1)
        receive("b", "two", 2)
        notifier.announce("alice", isCircle = false)
        assertEquals(listOf("one", "two"), texts())
        assertEquals(2, shown()!!.actions.size)

        db.messageDao().deleteById("a")
        notifier.refresh("alice")
        assertEquals(listOf("two"), texts())

        db.messageDao().deleteById("b")
        notifier.refresh("alice")
        assertNull(shown())
    }

    @Test fun `deletions across chats update every notification`() = runBlocking {
        receive("a", "one", 1)
        db.messageDao().insert(
            MessageEntity(
                id = "c", peerId = "family", groupId = "family", senderPublicKeyHex = "alice", content = "two",
                timestamp = 2, isMine = false
            )
        )
        notifier.announce("alice", isCircle = false)
        notifier.announce("family", isCircle = true)
        assertEquals(setOf("alice", "family"), AppNotifications.shownConversations(app).toSet())

        db.messageDao().deleteAllFromSender("alice")
        notifier.refreshAll()
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun `an update never brings back a dismissed notification`() = runBlocking {
        receive("a", "one", 1)
        notifier.refresh("alice")
        assertNull(shown())
    }

    @Test fun `app lock hides the actions`() = runBlocking {
        prefs.setAppLockEnabled(true)
        prefs.settings.first { it.appLockEnabled }
        receive("a", "one", 1)
        notifier.announce("alice", isCircle = false)
        assertNull(shown()!!.actions)
        prefs.setAppLockEnabled(false)
    }

    @Test fun `a reaction to an own message is announced, replaced and withdrawn`() = runBlocking {
        val mine = MessageEntity(
            id = "m", peerId = "alice", senderPublicKeyHex = "me", content = "Dinner?", timestamp = 1, isMine = true
        )
        fun reactions() = manager.activeNotifications.filter { it.id == AppNotifications.ID_REACTION }
            .map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
        notifier.announceReaction(mine, "alice", "👍")
        notifier.announceReaction(mine, "alice", "❤️")
        assertEquals(1, reactions().size)
        assertTrue(reactions().single().let { "❤️" in it && "Dinner?" in it })
        notifier.announceReaction(mine, "alice", "")
        assertEquals(emptyList<String>(), reactions())

        notifier.announceReaction(mine, "alice", "👍")
        AppNotifications.cancelConversation(app, "alice")
        assertEquals(emptyList<String>(), reactions())
    }

    @Test fun `deleting a message clears only the reactions to it`() {
        val prefix = AppNotifications.reactionTag("alice", "a", "alice")
        val other = AppNotifications.reactionTag("alice", "ab", "alice")
        for (tag in listOf(prefix, other)) {
            manager.notify(
                tag, AppNotifications.ID_REACTION,
                NotificationCompat.Builder(app, AppNotifications.CHANNEL_MESSAGES)
                    .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(tag).build()
            )
        }
        AppNotifications.cancelReactionsTo(app, "alice", "a")
        assertEquals(listOf(other), manager.activeNotifications.map { it.tag })
        AppNotifications.cancelConversation(app, "alice")
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun `clearing all messages clears their notifications and no others`() = runBlocking {
        receive("a", "one", 1)
        notifier.announce("alice", isCircle = false)
        val mine = MessageEntity(id = "m", peerId = "alice", senderPublicKeyHex = "me", content = "hi", timestamp = 2, isMine = true)
        notifier.announceReaction(mine, "alice", "\uD83D\uDC4D")
        val alert = NotificationCompat.Builder(app, AppNotifications.CHANNEL_ALERTS)
            .setSmallIcon(com.locapeer.R.drawable.ic_notif_alert).setContentTitle("SOS").build()
        manager.notify("alice", 7, alert)
        assertEquals(3, manager.activeNotifications.size)

        AppNotifications.cancelAllConversations(app)
        assertEquals(listOf(7), manager.activeNotifications.map { it.id })
    }

    @Test fun `a shared location is announced as one, not as its link`() = runBlocking {
        val link = "https://www.openstreetmap.org/?mlat=51.5&mlon=-0.12#map=16/51.5/-0.12"
        receive("a", link, 1)
        receive("b", "My current location: $link", 2)
        receive("c", "By the fountain $link", 3)
        receive("d", "https://example.com/?mlat=51.5&mlon=-0.12", 4)
        notifier.announce("alice", isCircle = false)
        assertEquals(
            listOf("📍 Location", "📍 Location", "By the fountain", "https://example.com/?mlat=51.5&mlon=-0.12"),
            texts()
        )
    }
}

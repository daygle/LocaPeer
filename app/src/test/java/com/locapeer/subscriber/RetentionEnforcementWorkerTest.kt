package com.locapeer.subscriber

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PendingRequestEntity
import com.locapeer.messaging.MessageNotifier
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.util.AppNotifications
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The daily run deletes what is older than the retention, and nothing else. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RetentionEnforcementWorkerTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val tray = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val prefs = mock(AppPreferences::class.java)
    private val now = System.currentTimeMillis()
    private lateinit var db: AppDatabase
    private lateinit var notifier: MessageNotifier

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        AppNotifications.ensureChannels(app)
        `when`(prefs.mutedConversationIds).thenReturn(flowOf(emptySet()))
        notifier = MessageNotifier(app, db.messageDao(), db.peerDao(), db.circleDao(), prefs, tray)
    }

    @After fun tearDown() = db.close()

    private fun keep(locationDays: Int, messageDays: Int) {
        `when`(prefs.settings).thenReturn(
            flowOf(AppSettings(localLocationRetentionDays = locationDays, localMessageRetentionDays = messageDays))
        )
    }

    private suspend fun run() = RetentionEnforcementWorker(
        app, mock(WorkerParameters::class.java), prefs, db.peerSharingConfigDao(), db.peerDao(), db.heartbeatDao(),
        db.messageDao(), db.circleReceiptDao(), db.messageReactionDao(), db.pendingRequestDao(),
        db.pendingMessageDao(), db.notificationRecordDao(), mock(KeyManager::class.java), CryptoUtils(),
        mock(NostrRelayClient::class.java), notifier
    ).doWork()

    private suspend fun message(id: String, ageDays: Long, mine: Boolean = false) = db.messageDao().insert(
        MessageEntity(
            id = id, peerId = "alice", senderPublicKeyHex = if (mine) "me" else "alice", content = id,
            timestamp = now - ageDays * 86_400_000L, isMine = mine
        )
    )

    private suspend fun position(device: String, ageDays: Long) = db.heartbeatDao().insert(
        HeartbeatEntity(
            deviceId = device, displayName = device, timestamp = now - ageDays * 86_400_000L, lat = 1.0, lng = 1.0,
            accuracy = 5f, battery = 80, motionState = "STILL", expectedIntervalSeconds = 60
        )
    )

    private suspend fun messages() =
        listOf("old", "oldMine", "new").let { ids -> ids.filter { it in db.messageDao().existingMessageIds(ids) } }

    @Test fun `it deletes sent and received messages, and what the tray quotes of them`() = runBlocking {
        keep(locationDays = 0, messageDays = 7)
        message("old", ageDays = 8)
        message("oldMine", ageDays = 8, mine = true)
        notifier.announce("alice", isCircle = false)
        assertEquals(listOf("alice"), AppNotifications.shownConversations(app))

        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals(emptyList<String>(), messages())
        assertEquals(emptyList<String>(), AppNotifications.shownConversations(app))
    }

    @Test fun `it deletes the user's own positions like the contacts'`() = runBlocking {
        keep(locationDays = 7, messageDays = 0)
        for (device in listOf("me", "alice")) {
            position(device, ageDays = 8)
            position(device, ageDays = 1)
        }
        message("old", ageDays = 400)
        run()
        assertEquals(2, db.heartbeatDao().getLatestHeartbeatPerDevice().first().size)
        for (device in listOf("me", "alice")) {
            assertEquals(1, db.heartbeatDao().getHeartbeatsForDay(device, 0, Long.MAX_VALUE).first().size)
        }
        assertEquals(listOf("old"), messages())
    }

    @Test fun `a run that deletes nothing leaves a file opened just now`() = runBlocking {
        keep(locationDays = 7, messageDays = 7)
        message("new", ageDays = 1)
        val opened = File(app.cacheDir, "attachments/open-1/photo.jpg").apply { parentFile!!.mkdirs(); writeText("x") }
        run()
        assertEquals(true, opened.exists())

        message("old", ageDays = 8)
        run()
        assertEquals(false, opened.exists())
        assertEquals(listOf("new"), messages())
    }

    @Test fun `an expired track request takes its notification along`() = runBlocking {
        keep(locationDays = 0, messageDays = 0)
        for ((sender, ageDays) in listOf("old" to 31L, "new" to 1L)) {
            db.pendingRequestDao().upsert(
                PendingRequestEntity(sender, sender, "", receivedAt = now - ageDays * 86_400_000L)
            )
            tray.notify(
                sender, NOTIF_ID_TRACK_REQUEST,
                Notification.Builder(app, CHANNEL_ID_ALERTS).setSmallIcon(android.R.drawable.ic_dialog_info).build()
            )
        }
        run()
        assertEquals(listOf("new"), tray.activeNotifications.map { it.tag })
    }
}

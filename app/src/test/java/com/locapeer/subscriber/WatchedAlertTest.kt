package com.locapeer.subscriber

import android.app.Application
import android.app.Notification
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.beacon.LiveViewPayload
import com.locapeer.beacon.LiveViewRegistry
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.notifications.NotificationHistory
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Duration

/** "Notify When Watched": the user is told when a contact opens their location. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class WatchedAlertTest {
    private val alex = "a".repeat(64)
    private val shown = mutableListOf<String>()
    private val registry = LiveViewRegistry()

    private fun events(
        settings: AppSettings,
        config: PeerSharingConfig? = null,
        beforePost: () -> Unit = {},
    ): LiveViewEvents {
        val peer = PeerEntity(
            deviceId = alex, displayName = "Alex", publicKeyHex = alex, relayUrl = "",
            locationRole = PeerEntity.ROLE_SEND_RECEIVE
        )
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(settings))
        return LiveViewEvents(
            context = RuntimeEnvironment.getApplication(),
            peerDao = mock(PeerDao::class.java, Answer { if (it.method.name == "getPeer") peer else Unit }),
            sharingConfigDao = mock(PeerSharingConfigDao::class.java, Answer { if (it.method.name == "getForPeer") config else Unit }),
            prefs = prefs,
            liveViewRegistry = registry,
            notificationHistory = mock(NotificationHistory::class.java, Answer { call ->
                beforePost()
                call.arguments.filterIsInstance<Notification>().forEach {
                    shown += it.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
                }
                null
            })
        )
    }

    /** Alex looks at us for [minutes]: their app asks every 20 seconds. */
    private fun LiveViewEvents.watch(minutes: Int) = runBlocking {
        repeat(minutes * 3) {
            processLiveViewRequest(
                NostrEvent(
                    id = "r$it", pubkey = alex, createdAt = 0, kind = NostrEventKind.LIVE_VIEW_REQUEST, tags = emptyList(),
                    content = Json.encodeToString(LiveViewPayload(alex, System.currentTimeMillis()))
                )
            )
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        }
    }

    private val watched = AppSettings(notifyWhenWatched = true, heartbeatEnabled = true)

    @Test
    fun `one alert per viewing, and a new one for a later viewing`() {
        val events = events(watched)
        events.watch(minutes = 14)
        assertEquals(listOf("Alex is watching you live"), shown)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        events.watch(minutes = 1)
        assertEquals(2, shown.size)
    }

    @Test
    fun `the alert comes with Live Boost off too, without speeding anything up`() {
        val events = events(watched.copy(allowLiveBoost = false))
        events.watch(minutes = 14)
        assertEquals(listOf("Alex is viewing your location"), shown)
        assertEquals(emptySet<String>(), registry.activeViewers(SystemClock.elapsedRealtime()))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        events.watch(minutes = 1)
        assertEquals(2, shown.size)
    }

    @Test
    fun `a failed alert is reported and retried for the same live view request`() = runBlocking {
        var failNext = true
        val events = events(watched, beforePost = {
            if (failNext) {
                failNext = false
                error("notification failed")
            }
        })
        val request = NostrEvent(
            id = "retry", pubkey = alex, createdAt = 0, kind = NostrEventKind.LIVE_VIEW_REQUEST,
            tags = emptyList(), content = Json.encodeToString(LiveViewPayload(alex, System.currentTimeMillis()))
        )
        try {
            events.processLiveViewRequest(request)
            fail("A failed alert must be reported")
        } catch (e: IllegalStateException) {
            assertEquals("notification failed", e.message)
        }
        events.processLiveViewRequest(request)
        assertEquals(listOf("Alex is watching you live"), shown)
    }

    @Test
    fun `no alert unless asked for, nor while nothing is shared with the contact`() {
        for (boost in listOf(true, false)) {
            events(watched.copy(notifyWhenWatched = false, allowLiveBoost = boost)).watch(minutes = 1)
            events(watched.copy(heartbeatEnabled = false, allowLiveBoost = boost)).watch(minutes = 1)
            events(watched.copy(allowLiveBoost = boost), PeerSharingConfig(alex, sharingEnabled = false)).watch(minutes = 1)
        }
        assertEquals(emptyList<String>(), shown)
    }
}

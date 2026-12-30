package com.locapeer.subscriber

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.CircleReceiptDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.nostr.LegacySighting
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.nostr.RelayUpdate
import com.locapeer.peer.OutdatedContacts
import com.locapeer.settings.AppPreferences
import com.locapeer.supervised.SupervisionApprovalManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class HeartbeatReceiverRetryTest {
    @Test fun `failed location event retries and is marked only after replay`() = runBlocking {
        checkRetry(NostrEventKind.HEARTBEAT)
    }

    @Test fun `failed live-view request retries locally without relay replay`() = runBlocking {
        checkRetry(NostrEventKind.LIVE_VIEW_REQUEST)
    }

    @Test fun `exhausted live-view retries do not hold catch-up open`() = runBlocking {
        checkRetry(NostrEventKind.LIVE_VIEW_REQUEST, liveAlwaysFails = true)
    }

    @Test fun `live-view retries stop after their bounded attempts`() = runBlocking {
        var calls = 0
        val event = NostrEvent(id = "live", pubkey = "sender", createdAt = 1, kind = NostrEventKind.LIVE_VIEW_REQUEST)
        val handled = retryLiveViewRequest(event, { calls++; error("unavailable") }, timeoutMs = 1_000, initialDelayMs = 1, attempts = 4)
        assertEquals(false, handled)
        assertEquals(4, calls)
    }

    @Test fun `cancelled live-view retries stop without another attempt`() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        val event = NostrEvent(id = "live", pubkey = "sender", createdAt = 1, kind = NostrEventKind.LIVE_VIEW_REQUEST)
        val job = launch {
            retryLiveViewRequest(event, { calls++; started.complete(Unit); error("unavailable") }, initialDelayMs = 10_000)
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(1, calls)
    }

    @Test fun `stale live-view request returned by handler is not retried`() = runBlocking {
        var calls = 0
        val event = NostrEvent(id = "stale", pubkey = "sender", createdAt = 1, kind = NostrEventKind.LIVE_VIEW_REQUEST)
        assertTrue(retryLiveViewRequest(event, { calls++ }, initialDelayMs = 1))
        assertEquals(1, calls)
    }

    private suspend fun checkRetry(kind: Int, liveAlwaysFails: Boolean = false) {
        val updates = MutableSharedFlow<RelayUpdate>()
        val retries = CopyOnWriteArrayList<Pair<NostrEvent, String>>()
        val processed = CopyOnWriteArrayList<NostrEvent>()
        val retryRequested = CountDownLatch(1)
        val processedAfterReplay = CountDownLatch(1)
        val catchUpFinished = CountDownLatch(1)
        val firstLiveAttempt = CountDownLatch(1)
        val calls = AtomicInteger()
        val relay = mock(NostrRelayClient::class.java, Answer { invocation ->
            when {
                invocation.method.name.startsWith("getUpdates") -> updates
                invocation.method.name == "getRelayStatus" -> MutableStateFlow(mapOf("relay" to true))
                invocation.method.name.startsWith("getLegacySightings") -> MutableSharedFlow<LegacySighting>()
                invocation.method.name == "getOkEvents" || invocation.method.name == "getRefusedEvents" -> MutableSharedFlow<String>()
                invocation.method.name.startsWith("retryInbound") -> {
                    retries += invocation.getArgument<NostrEvent>(0) to invocation.getArgument<String>(1)
                    retryRequested.countDown()
                    null
                }
                invocation.method.name.startsWith("rememberProcessed") -> {
                    processed += invocation.getArgument<NostrEvent>(0)
                    processedAfterReplay.countDown()
                    null
                }
                else -> RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val location = mock(LocationEvents::class.java, Answer { invocation ->
            if (invocation.method.name == "processEvent" && calls.incrementAndGet() == 1) error("location failed")
            RETURNS_DEFAULTS.answer(invocation)
        })
        val live = mock(LiveViewEvents::class.java, Answer { invocation ->
            if (invocation.method.name == "processLiveViewRequest") {
                val attempt = calls.incrementAndGet()
                if (attempt == 1 || liveAlwaysFails) {
                    firstLiveAttempt.countDown()
                    error("live view failed")
                }
            }
            RETURNS_DEFAULTS.answer(invocation)
        })
        val heartbeatStore = mock(HeartbeatStore::class.java, Answer { invocation ->
            if (invocation.method.name == "catchUpFinished") catchUpFinished.countDown()
            RETURNS_DEFAULTS.answer(invocation)
        })
        val keys = mock(KeyManager::class.java, Answer { invocation ->
            if (invocation.method.name == "ensureKeypair") "private" to "public" else RETURNS_DEFAULTS.answer(invocation)
        })
        val approvals = mock(SupervisionApprovalManager::class.java, Answer { invocation ->
            if (invocation.method.name == "getPending") MutableStateFlow(null) else RETURNS_DEFAULTS.answer(invocation)
        })
        val receiver = HeartbeatReceiver(
            context = RuntimeEnvironment.getApplication(),
            relayClient = relay,
            keyManager = keys,
            messageDao = mock(MessageDao::class.java),
            circleReceiptDao = mock(CircleReceiptDao::class.java),
            peerDao = mock(PeerDao::class.java),
            prefs = mock(AppPreferences::class.java),
            supervisionApprovalManager = approvals,
            outdatedContacts = mock(OutdatedContacts::class.java),
            heartbeatStore = heartbeatStore,
            locationEvents = location,
            liveViewEvents = live,
            messageEvents = mock(MessageEvents::class.java),
            supervisionEvents = mock(SupervisionEvents::class.java),
            circleEvents = mock(CircleEvents::class.java),
            contactEvents = mock(ContactEvents::class.java),
        )
        val event = NostrEvent(id = "event", pubkey = "sender", createdAt = Instant.now().epochSecond, kind = kind)
        val update = RelayUpdate.Event(event, event.createdAt, "wrap-id")
        try {
            receiver.start()
            withTimeout(5_000) { while (updates.subscriptionCount.value == 0) delay(10) }
            updates.emit(update)
            if (kind == NostrEventKind.LIVE_VIEW_REQUEST) {
                assertTrue("The live request must be attempted", firstLiveAttempt.await(5, TimeUnit.SECONDS))
                assertEquals(emptyList<NostrEvent>(), processed)
                // No second event is sent. A relay that does not store the wrap cannot replay it.
                updates.emit(RelayUpdate.CatchUpComplete("lp-catchup"))
                if (!liveAlwaysFails) {
                    assertTrue("The local retry must finish", processedAfterReplay.await(5, TimeUnit.SECONDS))
                }
                assertTrue("Catch-up must finish after the ordered retry", catchUpFinished.await(15, TimeUnit.SECONDS))
                assertEquals(emptyList<Pair<NostrEvent, String>>(), retries)
            } else {
                assertTrue("The failed event must request replay", retryRequested.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(event to "wrap-id"), retries)
                assertEquals(emptyList<NostrEvent>(), processed)
                assertEquals(1, calls.get())
                updates.emit(update)
                assertTrue("The replayed event must finish", processedAfterReplay.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(event to "wrap-id"), retries)
            }
            assertEquals(if (liveAlwaysFails) 4 else 2, calls.get())
            assertEquals(if (liveAlwaysFails) emptyList() else listOf(event), processed)
        } finally {
            val field = HeartbeatReceiver::class.java.getDeclaredField("scope").apply { isAccessible = true }
            (field.get(receiver) as CoroutineScope).cancel()
        }
    }
}

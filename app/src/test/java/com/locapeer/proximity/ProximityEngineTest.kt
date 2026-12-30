package com.locapeer.proximity

import com.locapeer.sharing.windowAroundNow
import kotlinx.serialization.json.Json
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.location.FusedLocationProviderClient
import android.os.Looper
import android.app.Application
import android.location.Location
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.dao.ProximityAlertDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.ProximityAlertEntity
import com.locapeer.notifications.ContactAlerts
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

/** An arrival must survive changes to other contacts' alerts, but not a change to its own. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class ProximityEngineTest {
    private val peerId = "peer-1"
    private val alerts = mock(ContactAlerts::class.java)
    private val store = mock(ProximityStateStore::class.java)
    private val dao = mock(ProximityAlertDao::class.java)

    /**
     * A peer seen far away arrives next to us. Every lookup of their alert finds that some alert was
     * just changed, and answers with [alertAtLookup] for the first, second and later lookups.
     */
    private fun arrive(alertAtLookup: (Int) -> ProximityAlertEntity?): List<String> {
        lateinit var generation: AtomicLong
        var lookups = 0
        `when`(dao.getAll()).thenReturn(emptyFlow())
        runBlocking {
            `when`(store.read(peerId)).thenReturn(ProximityPeerState(nearby = false, lastNotifiedAtMs = 0L))
            `when`(dao.getForPeer(peerId)).thenAnswer {
                generation.incrementAndGet()
                alertAtLookup(++lookups)
            }
        }
        val engine = ProximityEngine(RuntimeEnvironment.getApplication(), dao, store, alerts)
        generation = field("alertsCacheGeneration").get(engine) as AtomicLong
        field("cachedOwnLocation").set(engine, ownFix(accuracyM = 10f))
        field("lastOwnLocationFetchAt").set(engine, SystemClock.elapsedRealtime())
        runBlocking {
            engine.evaluate(besideUs())
        }
        return mockingDetails(alerts).invocations.map { it.method.name }
    }

    private fun besideUs() = HeartbeatEntity(
        deviceId = peerId,
        displayName = "Alex",
        timestamp = System.currentTimeMillis(),
        lat = 0.001,
        lng = 0.0,
        accuracy = 10f,
        battery = 80,
        motionState = "STILL",
        expectedIntervalSeconds = 60
    )

    private fun ownFix(accuracyM: Float) = Location("test").apply {
        latitude = 0.0
        longitude = 0.0
        accuracy = accuracyM
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    private fun field(name: String) =
        ProximityEngine::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test
    fun `failed notification is retried for the same position`() = runBlocking {
        var attempts = 0
        val failingAlerts = mock(ContactAlerts::class.java) { call ->
            if (call.method.name == "show" && ++attempts == 1) error("post failed")
            null
        }
        `when`(dao.getAll()).thenReturn(emptyFlow())
        `when`(store.read(peerId)).thenReturn(ProximityPeerState(nearby = false, lastNotifiedAtMs = 0L))
        `when`(dao.getForPeer(peerId)).thenReturn(ProximityAlertEntity(peerId))
        val engine = ProximityEngine(RuntimeEnvironment.getApplication(), dao, store, failingAlerts)
        field("cachedOwnLocation").set(engine, ownFix(accuracyM = 10f))
        field("lastOwnLocationFetchAt").set(engine, SystemClock.elapsedRealtime())
        val beat = besideUs()
        try {
            engine.evaluate(beat)
            fail("notification failure must reach the receiver")
        } catch (e: IllegalStateException) {
            assertEquals("post failed", e.message)
        }
        engine.evaluate(beat)
        engine.evaluate(beat)
        assertEquals(2, attempts)
        assertEquals(1, mockingDetails(failingAlerts).invocations.count { it.method.name == "tellPeer" })
    }

    @Test
    fun `a state that could not be saved does not repeat the alert at the next position`() = runBlocking {
        val saved = mutableListOf<ProximityPeerState>()
        var saveAttempts = 0
        val failingStore = mock(ProximityStateStore::class.java) { call ->
            when (call.method.name) {
                "read" -> ProximityPeerState(nearby = false, lastNotifiedAtMs = 0L)
                "save" -> {
                    if (++saveAttempts <= 2) error("save failed")
                    saved += call.arguments[1] as ProximityPeerState
                    null
                }
                else -> null
            }
        }
        `when`(dao.getAll()).thenReturn(emptyFlow())
        `when`(dao.getForPeer(peerId)).thenReturn(ProximityAlertEntity(peerId))
        val engine = ProximityEngine(RuntimeEnvironment.getApplication(), dao, failingStore, alerts)
        field("cachedOwnLocation").set(engine, ownFix(accuracyM = 10f))
        field("lastOwnLocationFetchAt").set(engine, SystemClock.elapsedRealtime())
        val beat = besideUs()
        repeat(4) { engine.evaluate(beat.copy(timestamp = beat.timestamp + it)) }
        assertEquals(listOf("show", "tellPeer"), mockingDetails(alerts).invocations.map { it.method.name })
        assertEquals("saved at the third position, and then left alone", 3, saveAttempts)
        assertEquals(true, saved.single().nearby)
        assertTrue("the cooldown is kept", saved.single().lastNotifiedAtMs > 0L)
    }

    @Test
    fun `an arrival is reported although another alert changes meanwhile`() {
        assertEquals(listOf("show", "tellPeer"), arrive { ProximityAlertEntity(peerId) })
    }

    @Test
    fun `an alert switched off while the position is judged does not go off`() {
        assertEquals(emptyList<String>(), arrive { ProximityAlertEntity(peerId, active = it == 1) })
        assertEquals(emptyList<String>(), arrive { ProximityAlertEntity(peerId, active = it <= 2) })
    }

    @Test
    fun `an alert deleted while the position is judged does not go off`() {
        assertEquals(emptyList<String>(), arrive { lookup -> ProximityAlertEntity(peerId).takeIf { lookup <= 2 } })
    }

    /** The active fetches made for two positions in a row, when the last known fix has [passiveAccuracyM]. */
    private fun activeFetches(passiveAccuracyM: Float, activeAccuracyM: Float?, peer: HeartbeatEntity = besideUs()): Int {
        var fetches = 0
        val client = mock(FusedLocationProviderClient::class.java) { call ->
            when (call.method.name) {
                "getLastLocation" -> Tasks.forResult(ownFix(passiveAccuracyM))
                "getCurrentLocation" -> {
                    fetches++
                    Tasks.forResult(activeAccuracyM?.let(::ownFix))
                }
                else -> null
            }
        }
        `when`(dao.getAll()).thenReturn(emptyFlow())
        runBlocking {
            `when`(store.read(peerId)).thenReturn(ProximityPeerState(nearby = false, lastNotifiedAtMs = 0L))
            `when`(dao.getForPeer(peerId)).thenReturn(ProximityAlertEntity(peerId, radiusMetres = 500))
        }
        val engine = ProximityEngine(RuntimeEnvironment.getApplication(), dao, store, alerts)
        field("fusedLocation").set(engine, client)
        val main = shadowOf(Looper.getMainLooper())
        repeat(2) {
            val done = CoroutineScope(Dispatchers.IO).launch { engine.evaluate(peer) }
            while (!done.isCompleted) main.idle()
        }
        return fetches
    }

    private fun alertsShown() = mockingDetails(alerts).invocations.count { it.method.name == "show" }

    @Test
    fun `an own fix too imprecise for the alert is replaced by a better one`() {
        assertEquals(1, activeFetches(passiveAccuracyM = 2000f, activeAccuracyM = 30f))
        assertEquals(1, alertsShown())
    }

    @Test
    fun `without a better own fix the next position does not ask again`() {
        assertEquals(1, activeFetches(passiveAccuracyM = 2000f, activeAccuracyM = null))
        assertEquals(0, alertsShown())
    }

    @Test
    fun `an own fix precise enough costs no active fetch`() {
        assertEquals(0, activeFetches(passiveAccuracyM = 200f, activeAccuracyM = 30f))
        assertEquals(1, alertsShown())
    }

    /** Alerts for two positions beside us, in a window that began since the one before them. */
    private fun shownInWindow(reportAtStart: Boolean): Int {
        `when`(dao.getAll()).thenReturn(emptyFlow())
        runBlocking {
            `when`(store.read(peerId)).thenReturn(ProximityPeerState(nearby = true, lastNotifiedAtMs = 0L))
            `when`(dao.getForPeer(peerId)).thenReturn(
                ProximityAlertEntity(
                    peerId, scheduleRules = Json.encodeToString(listOf(windowAroundNow(10))), reportAtStart = reportAtStart
                )
            )
        }
        val engine = ProximityEngine(RuntimeEnvironment.getApplication(), dao, store, alerts)
        field("cachedOwnLocation").set(engine, ownFix(accuracyM = 10f))
        field("lastOwnLocationFetchAt").set(engine, SystemClock.elapsedRealtime())
        val before = besideUs().let { it.copy(timestamp = it.timestamp - 30 * 60_000L) }
        runBlocking {
            engine.evaluate(besideUs(), previous = before)
            engine.evaluate(besideUs(), previous = besideUs())
        }
        return alertsShown()
    }

    @Test
    fun `someone already near when the schedule starts is reported once if asked for`() =
        assertEquals(1, shownInWindow(reportAtStart = true))

    @Test
    fun `someone already near when the schedule starts is not reported without the switch`() =
        assertEquals(0, shownInWindow(reportAtStart = false))

    @Test
    fun `an imprecise own fix will do for someone far away`() {
        // ~111 km from us, then ~5.6 km, which 2 km either way still leaves open.
        assertEquals(0, activeFetches(passiveAccuracyM = 2000f, activeAccuracyM = 30f, peer = besideUs().copy(lat = 1.0)))
        assertEquals(1, activeFetches(passiveAccuracyM = 3000f, activeAccuracyM = 30f, peer = besideUs().copy(lat = 0.05)))
    }
}

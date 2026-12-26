package com.locapeer.proximity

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
        field("cachedOwnLocation").set(engine, Location("test").apply {
            latitude = 0.0
            longitude = 0.0
            accuracy = 10f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        field("lastOwnLocationFetchAt").set(engine, SystemClock.elapsedRealtime())
        runBlocking {
            engine.evaluate(
                HeartbeatEntity(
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
            )
        }
        return mockingDetails(alerts).invocations.map { it.method.name }
    }

    private fun field(name: String) =
        ProximityEngine::class.java.getDeclaredField(name).apply { isAccessible = true }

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
}

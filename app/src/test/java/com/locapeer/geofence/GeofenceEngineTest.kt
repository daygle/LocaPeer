package com.locapeer.geofence

import com.locapeer.sharing.windowAroundNow
import kotlinx.serialization.json.Json
import android.content.Context
import com.locapeer.data.dao.ActiveGeofence
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.entity.GeofenceAssignmentEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.notifications.ContactAlerts
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * Behavioural tests for the polygon-specific paths in [GeofenceEngine]: the accuracy gate
 * before a polygon arrival counts, seeding the initial inside/outside state from the stored
 * previous heartbeat, and the per-area shape cache.
 *
 * The engine's observable effects are its notification bookkeeping and shape cache,
 * both of which are read back by reflection rather than by asserting on Android
 * notifications: the transition decision (which is what these tests cover) writes the
 * cooldown entry before the alert is handed to [ContactAlerts], which is mocked here, so
 * no Android notification stack is needed.
 */
class GeofenceEngineTest {

    private lateinit var context: Context
    private lateinit var assignmentDao: GeofenceAssignmentDao
    private lateinit var geofenceDao: GeofenceDao

    private val deviceId = "peer-1"
    private val assignmentFlow = MutableStateFlow<List<GeofenceAssignmentEntity>>(emptyList())
    private val geofenceFlow = MutableStateFlow<List<GeofenceEntity>>(emptyList())
    private var activeFences: List<ActiveGeofence> = emptyList()

    /** ~1.1 km square around the origin; its area-equivalent radius is ~628 m. */
    private val squareRing = "0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0"

    private fun fence(
        triggerOn: String = "BOTH",
        polygon: String? = squareRing
    ) = ActiveGeofence(
        id = "fence-1",
        name = "Square",
        lat = 0.005,
        lng = 0.005,
        radiusMetres = 628,
        triggerOn = triggerOn,
        scheduleRules = "",
        polygon = polygon
    )

    private fun assignment(active: Boolean = true) = GeofenceAssignmentEntity(
        id = "assignment-1",
        geofenceId = "fence-1",
        trackedDeviceId = deviceId,
        triggerOn = "BOTH",
        active = active
    )

    /**
     * Replays the stored rows for fence-1 before the engine starts. The engine's startup
     * collectors prune inside/notification state for areas and assignments they do not know
     * about, and both flows are empty by default here, so a first emission could otherwise wipe
     * the very bookkeeping these tests assert on mid-test - including the inside state that
     * turns a sharp fix into an arrival instead of a first-ever (silent) observation.
     * Seeding the rows makes the prune harmless whenever the emission lands.
     */
    private fun seedGeofenceRow() {
        assignmentFlow.value = listOf(assignment())
        geofenceFlow.value = listOf(
            GeofenceEntity(
                id = "fence-1",
                name = "Square",
                lat = 0.005,
                lng = 0.005,
                radiusMetres = 628,
                polygon = squareRing
            )
        )
    }

    private fun heartbeat(
        lat: Double,
        lng: Double,
        accuracy: Float,
        timestamp: Long = System.currentTimeMillis()
    ) = HeartbeatEntity(
        deviceId = deviceId,
        displayName = "Alex",
        timestamp = timestamp,
        lat = lat,
        lng = lng,
        accuracy = accuracy,
        battery = 80,
        motionState = "STILL",
        expectedIntervalSeconds = 60
    )

    @Before
    fun setUp() {
        context = mock(Context::class.java)
        assignmentDao = mock(GeofenceAssignmentDao::class.java)
        geofenceDao = mock(GeofenceDao::class.java)

        `when`(assignmentDao.observeAll()).thenReturn(assignmentFlow)
        `when`(geofenceDao.getAllGeofences()).thenReturn(geofenceFlow)
        `when`(context.getString(anyInt(), any(), any())).thenReturn("notification")
        `when`(context.getString(anyInt(), any())).thenReturn("notification")
        `when`(context.getString(anyInt())).thenReturn("notification")

        runBlocking {
            `when`(assignmentDao.getActiveGeofencesForDevice(deviceId))
                .thenAnswer { activeFences }
        }
    }

    private fun engine(alerts: ContactAlerts = mock(ContactAlerts::class.java)): GeofenceEngine = GeofenceEngine(
        context = context,
        geofenceAssignmentDao = assignmentDao,
        geofenceDao = geofenceDao,
        contactAlerts = alerts
    )

    private fun insideState(engine: GeofenceEngine): Map<*, *> = readField(engine, "insideState") as Map<*, *>

    private fun notifiedKeys(engine: GeofenceEngine): Set<*> =
        (readField(engine, "lastNotifiedAt") as Map<*, *>).keys

    private fun shapeCache(engine: GeofenceEngine): Map<*, *> = readField(engine, "shapeCache") as Map<*, *>

    private fun readField(engine: GeofenceEngine, name: String): Any? =
        GeofenceEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine)

    @Test
    fun `an arrival whose alert failed on the first look is reported at the next position`() = runBlocking {
        activeFences = listOf(fence())
        seedGeofenceRow()
        var calls = 0
        val alerts = mock(ContactAlerts::class.java) { call ->
            if (call.method.name == "show" && ++calls == 1) error("post failed")
            null
        }
        val engine = engine(alerts)
        val now = System.currentTimeMillis()
        val outside = heartbeat(0.05, 0.05, 10f, timestamp = now - 60_000L)
        val inside = heartbeat(0.005, 0.005, 10f, timestamp = now)
        // Nothing is remembered yet, as after a restart: the previous position says where they were.
        try {
            engine.evaluate(inside, outside)
            fail("notification failure must reach the caller")
        } catch (e: IllegalStateException) {
            assertEquals("post failed", e.message)
        }
        engine.evaluate(heartbeat(0.005, 0.005, 10f, timestamp = now + 60_000L), inside)
        assertEquals(2, calls)
    }

    @Test
    fun `failed notification is retried without repeating a completed fence`() = runBlocking {
        val first = fence()
        val second = first.copy(id = "fence-2")
        activeFences = listOf(first, second)
        seedGeofenceRow()
        assignmentFlow.value = assignmentFlow.value + assignment().copy(id = "assignment-2", geofenceId = second.id)
        geofenceFlow.value = geofenceFlow.value + geofenceFlow.value.first().copy(id = second.id)
        val calls = mutableListOf<String>()
        var failed = false
        val alerts = mock(ContactAlerts::class.java) { call ->
            if (call.method.name == "show") {
                val tag = call.arguments[1] as String
                calls += tag
                if (tag.startsWith("fence-2:") && !failed) {
                    failed = true
                    throw IllegalStateException("post failed")
                }
            }
            null
        }
        val engine = engine(alerts)
        val outside = heartbeat(0.05, 0.05, 10f)
        val inside = heartbeat(0.005, 0.005, 10f)
        engine.evaluate(outside, null)
        try {
            engine.evaluate(inside, outside)
            fail("notification failure must reach the receiver")
        } catch (e: IllegalStateException) {
            assertEquals("post failed", e.message)
        }
        engine.evaluate(inside, outside)
        assertEquals(listOf("fence-1:$deviceId", "fence-2:$deviceId", "fence-2:$deviceId"), calls)
    }

    @Test
    fun `a coarse fix inside a polygon is gated until a sharper arrival fix`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()

        runBlocking {
            // Seed the person outside the fence with a sharp fix.
            engine.evaluate(heartbeat(0.05, 0.05, accuracy = 10f), previous = null)
            // Inside the polygon, but 2000 m accuracy against a ~628 m fence: gated.
            engine.evaluate(
                heartbeat(0.005, 0.005, accuracy = 2000f),
                previous = heartbeat(0.05, 0.05, accuracy = 10f)
            )
        }

        assertEquals(false, insideState(engine)["fence-1:$deviceId"])
        assertNull(notifiedKeys(engine).firstOrNull { it == "fence-1:$deviceId:enter" })

        runBlocking {
            engine.evaluate(
                heartbeat(0.005, 0.005, accuracy = 10f),
                previous = heartbeat(0.005, 0.005, accuracy = 2000f)
            )
        }

        assertEquals(true, insideState(engine)["fence-1:$deviceId"])
        assertTrue(notifiedKeys(engine).contains("fence-1:$deviceId:enter"))
    }

    @Test
    fun `a coarse fix just outside a polygon still fires an exit`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()

        runBlocking {
            engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f), previous = null)
            // 0.05° away is far outside even with a 500 m accuracy buffer; exits are never gated.
            engine.evaluate(
                heartbeat(0.05, 0.05, accuracy = 500f),
                previous = heartbeat(0.005, 0.005, accuracy = 10f)
            )
        }

        assertTrue(notifiedKeys(engine).contains("fence-1:$deviceId:exit"))
    }

    @Test
    fun `a stored recent heartbeat inside the polygon seeds the inside state`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()

        runBlocking {
            // First evaluation after a restart: no in-memory state. The previous stored
            // heartbeat places the person inside, so the move outside is a real exit.
            engine.evaluate(
                heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now),
                previous = heartbeat(0.005, 0.005, accuracy = 20f, timestamp = now - 60_000)
            )
        }

        assertTrue(notifiedKeys(engine).contains("fence-1:$deviceId:exit"))
    }

    @Test
    fun `a stored heartbeat older than the seeding window does not seed`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()

        runBlocking {
            engine.evaluate(
                heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now),
                previous = heartbeat(
                    0.005, 0.005,
                    accuracy = 20f,
                    timestamp = now - 11 * 60 * 1000L
                )
            )
        }

        // First-ever observation seeds silently: the person was not observed leaving.
        assertTrue(notifiedKeys(engine).isEmpty())
        assertEquals(false, insideState(engine)["fence-1:$deviceId"])
    }

    @Test
    fun `an old position in a recent heartbeat does not seed`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()

        runBlocking {
            // Sent a minute ago, but the person was there twenty minutes ago.
            engine.evaluate(
                heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now),
                previous = heartbeat(0.005, 0.005, accuracy = 20f, timestamp = now - 60_000)
                    .copy(capturedAt = now - 20 * 60_000L)
            )
        }

        assertTrue(notifiedKeys(engine).isEmpty())
        assertEquals(false, insideState(engine)["fence-1:$deviceId"])
    }

    /** Sees the person inside, takes the alert away, brings it back and sees them far outside. */
    private fun leaveWhileUnwatched(without: List<GeofenceAssignmentEntity>): GeofenceEngine {
        val key = "fence-1:$deviceId"
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()
        runBlocking { engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f), previous = null) }
        assertEquals(true, insideState(engine)[key])

        assignmentFlow.value = without
        awaitTrue { insideState(engine)[key] == null }
        assignmentFlow.value = listOf(assignment())
        awaitTrue { (readField(engine, "wasActiveAssignment") as Map<*, *>)[key] == true }

        val now = System.currentTimeMillis()
        runBlocking {
            engine.evaluate(
                heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now),
                previous = heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now - 60_000)
            )
        }
        assertEquals(false, insideState(engine)[key])
        return engine
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue(condition())
    }

    @Test
    fun `a person who left while the alert was off is not reported as leaving`() {
        assertTrue(notifiedKeys(leaveWhileUnwatched(listOf(assignment(active = false)))).isEmpty())
    }

    @Test
    fun `a person who left before the alert was made again is not reported as leaving`() {
        assertTrue(notifiedKeys(leaveWhileUnwatched(emptyList())).isEmpty())
    }

    @Test
    fun `a coarse arrival first seen after a restart is reported by the sharper fix that follows`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()
        val outside = heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now - 120_000)
        val coarseInside = heartbeat(0.005, 0.005, accuracy = 2000f, timestamp = now - 60_000)
        val sharpInside = heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now)

        runBlocking {
            engine.evaluate(coarseInside, previous = outside)
            assertTrue(notifiedKeys(engine).isEmpty())
            engine.evaluate(sharpInside, previous = coarseInside)
        }

        assertTrue(notifiedKeys(engine).contains("fence-1:$deviceId:enter"))
    }

    @Test
    fun `a coarse stored heartbeat only seeds when it is clearly outside`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val now = System.currentTimeMillis()
        fun arrivedAfter(previousLat: Double): Boolean {
            val engine = engine()
            runBlocking {
                engine.evaluate(
                    heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now),
                    previous = heartbeat(previousLat, 0.005, accuracy = 2000f, timestamp = now - 60_000)
                )
            }
            assertEquals(true, insideState(engine)["fence-1:$deviceId"])
            return notifiedKeys(engine).contains("fence-1:$deviceId:enter")
        }

        // ~4.4 km past the edge with 2 km accuracy: outside whatever the error.
        assertTrue(arrivedAfter(previousLat = 0.05))
        // ~1.1 km past the edge: the person may have been inside all along.
        assertFalse(arrivedAfter(previousLat = 0.02))
    }

    @Test
    fun `an area id with a colon keeps its state when areas change`() {
        val id = "imported:1"
        activeFences = listOf(fence().copy(id = id))
        assignmentFlow.value = listOf(assignment().copy(geofenceId = id))
        val row = GeofenceEntity(id = id, name = "A", lat = 0.005, lng = 0.005, radiusMetres = 628, polygon = squareRing)
        geofenceFlow.value = listOf(row)
        val engine = engine()
        awaitTrue { (readField(engine, "savedShapes") as Map<*, *>).containsKey(id) }
        runBlocking { engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f), previous = null) }

        // Another area is added; this one is untouched.
        geofenceFlow.value = listOf(row, row.copy(id = "other"))
        awaitTrue { (readField(engine, "savedShapes") as Map<*, *>).containsKey("other") }
        runBlocking { engine.evaluate(heartbeat(0.05, 0.05, accuracy = 10f), previous = null) }

        assertTrue(notifiedKeys(engine).contains("$id:$deviceId:exit"))
    }

    @Test
    fun `the decoded polygon ring is cached per area and cleared when areas change`() {
        activeFences = listOf(fence())
        // Both startup collectors clear the shape cache unconditionally, so unlike the state
        // prune (which a seeded row survives) no fixture value makes a late first emission
        // harmless here. Give the engine flows that do not replay anything instead: then the
        // only emission is the one below, and no sleep is needed to get out of its way.
        val assignmentEmissions = MutableSharedFlow<List<GeofenceAssignmentEntity>>()
        val geofenceEmissions = MutableSharedFlow<List<GeofenceEntity>>()
        `when`(assignmentDao.observeAll()).thenReturn(assignmentEmissions)
        `when`(geofenceDao.getAllGeofences()).thenReturn(geofenceEmissions)
        val engine = engine()

        runBlocking {
            engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f), previous = null)
            engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f), previous = null)
        }
        assertEquals(1, shapeCache(engine).size)

        // A new geofence emission invalidates the cache, so an edited ring cannot keep
        // being evaluated from a stale decode. Wait for the collector to attach first, so
        // the emission cannot be dropped by a replay-less flow with no subscriber yet.
        runBlocking {
            withTimeout(5_000) { geofenceEmissions.subscriptionCount.first { it > 0 } }
            geofenceEmissions.emit(
                listOf(
                    GeofenceEntity(
                        id = "fence-1",
                        name = "Square",
                        lat = 0.005,
                        lng = 0.005,
                        radiusMetres = 628,
                        polygon = squareRing
                    )
                )
            )
        }

        val deadline = System.currentTimeMillis() + 2_000
        while (shapeCache(engine).isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("shape cache should be cleared by the geofence emission", shapeCache(engine).isEmpty())
        assertFalse(shapeCache(engine).containsKey("fence-1"))
    }

    @Test
    fun `an alert switched off while a position is being checked does not go off`() {
        seedGeofenceRow()
        activeFences = listOf(fence())
        lateinit var generation: java.util.concurrent.atomic.AtomicLong
        // Stubbed before the engine exists: its collectors call the same mock from another thread,
        // and a call in the middle of stubbing would take the answer for itself.
        runBlocking {
            `when`(assignmentDao.getActiveGeofencesForDevice(deviceId)).thenAnswer {
                activeFences.also {
                    // The first list was read just before the alert was switched off.
                    if (it.isNotEmpty()) generation.incrementAndGet()
                    activeFences = emptyList()
                }
            }
        }
        val engine = engine()
        generation = readField(engine, "cacheGeneration") as java.util.concurrent.atomic.AtomicLong
        val now = System.currentTimeMillis()
        runBlocking {
            engine.evaluate(
                heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now),
                previous = heartbeat(0.05, 0.05, accuracy = 10f, timestamp = now - 60_000)
            )
        }
        assertTrue(activeFences.isEmpty())
        assertTrue(notifiedKeys(engine).isEmpty())
    }

    @Test
    fun `a first look too close to the edge to tell does not turn into an arrival`() {
        activeFences = listOf(fence())
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()
        // ~56 m past the edge with 100 m accuracy: the person may well be inside.
        val unsure = heartbeat(0.0105, 0.005, accuracy = 100f, timestamp = now - 60_000)
        val inside = heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now)

        runBlocking {
            engine.evaluate(unsure, previous = null)
            assertNull(insideState(engine)["fence-1:$deviceId"])
            engine.evaluate(inside, previous = unsure)
        }

        assertEquals(true, insideState(engine)["fence-1:$deviceId"])
        assertTrue(notifiedKeys(engine).isEmpty())
    }

    /** The keys reported when someone inside since before the alert's window began is seen in it. */
    private fun reportedInWindow(reportAtStart: Boolean, triggerOn: String = "BOTH", startedMinutesAgo: Int = 10): Set<*> {
        activeFences = listOf(
            fence(triggerOn).copy(scheduleRules = Json.encodeToString(listOf(windowAroundNow(startedMinutesAgo))), reportAtStart = reportAtStart)
        )
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()
        val before = heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now - 30 * 60_000L)
        val inWindow = heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now)
        return runBlocking {
            engine.evaluate(inWindow, previous = before)
            val reported = notifiedKeys(engine).toSet()
            // Only the first look in the window reports it, whatever the cooldown says.
            (readField(engine, "lastNotifiedAt") as MutableMap<*, *>).clear()
            engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f), previous = inWindow)
            assertTrue(notifiedKeys(engine).isEmpty())
            reported
        }
    }

    @Test
    fun `someone already inside when the schedule starts is reported once if asked for`() {
        assertEquals(setOf("fence-1:$deviceId:enter"), reportedInWindow(reportAtStart = true))
        assertEquals(setOf("fence-1:$deviceId:enter"), reportedInWindow(reportAtStart = true, triggerOn = "ENTER"))
    }

    @Test
    fun `someone already inside is not reported without the switch, for leaving only or in the middle of a window`() {
        assertTrue(reportedInWindow(reportAtStart = false).isEmpty())
        assertTrue(reportedInWindow(reportAtStart = true, triggerOn = "EXIT").isEmpty())
        assertTrue(reportedInWindow(reportAtStart = true, startedMinutesAgo = 60).isEmpty())
    }

    @Test
    fun `a fix that can not tell does not report someone as inside when the schedule starts`() {
        activeFences = listOf(
            fence().copy(scheduleRules = Json.encodeToString(listOf(windowAroundNow(3))), reportAtStart = true)
        )
        seedGeofenceRow()
        val engine = engine()
        val now = System.currentTimeMillis()
        val before = heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now - 5 * 60_000L)
        // 40 m past the edge, then in the middle but give or take 2 km.
        val past = heartbeat(0.01036, 0.005, accuracy = 10f, timestamp = now - 20_000L)
        val coarse = heartbeat(0.005, 0.005, accuracy = 2_000f, timestamp = now - 10_000L)
        runBlocking {
            engine.evaluate(past, previous = before)
            engine.evaluate(coarse, previous = past)
            assertTrue(notifiedKeys(engine).isEmpty())
            engine.evaluate(heartbeat(0.005, 0.005, accuracy = 10f, timestamp = now), previous = coarse)
        }
        assertEquals(setOf("fence-1:$deviceId:enter"), notifiedKeys(engine))
    }
}

package com.locapeer.beacon

import com.locapeer.settings.AppSettings
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdaptiveIntervalManagerTest {

    private lateinit var manager: AdaptiveIntervalManager
    private lateinit var liveViewRegistry: LiveViewRegistry
    private val settings = AppSettings(
        stationaryIntervalMinutes = 15,
        walkingIntervalMinutes = 5,
        runningIntervalMinutes = 2,
        cyclingIntervalMinutes = 3,
        drivingIntervalMinutes = 2,
        lowBatteryIntervalMinutes = 30
    )

    @Before
    fun setUp() {
        liveViewRegistry = LiveViewRegistry()
        manager = AdaptiveIntervalManager(liveViewRegistry)
        manager.updateBattery(100)
    }

    @Test
    fun `each motion state maps to its configured interval`() {
        manager.updateMotionState(MotionState.STATIONARY)
        assertEquals(15 * 60_000L, manager.getIntervalMillis(settings))
        manager.updateMotionState(MotionState.WALKING)
        assertEquals(5 * 60_000L, manager.getIntervalMillis(settings))
        manager.updateMotionState(MotionState.RUNNING)
        assertEquals(2 * 60_000L, manager.getIntervalMillis(settings))
        manager.updateMotionState(MotionState.CYCLING)
        assertEquals(3 * 60_000L, manager.getIntervalMillis(settings))
        manager.updateMotionState(MotionState.DRIVING)
        assertEquals(2 * 60_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `unknown motion uses the walking interval`() {
        manager.updateMotionState(MotionState.UNKNOWN)
        assertEquals(5 * 60_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `sos overrides everything at 15 seconds`() {
        manager.setSosMode(enabled = true)
        manager.updateMotionState(MotionState.STATIONARY)
        manager.updateBattery(5)
        assertEquals(15_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `low battery stretches to the low-battery interval`() {
        manager.updateMotionState(MotionState.DRIVING)
        manager.updateBattery(19)
        assertEquals(30 * 60_000L, manager.getIntervalMillis(settings))
        manager.updateBattery(20)
        assertEquals(2 * 60_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `low battery interval is floored at one minute`() {
        manager.updateBattery(10)
        assertEquals(60_000L, manager.getIntervalMillis(settings.copy(lowBatteryIntervalMinutes = 0)))
    }

    @Test
    fun `motion interval is floored at 15 seconds`() {
        manager.updateMotionState(MotionState.DRIVING)
        assertEquals(15_000L, manager.getIntervalMillis(settings.copy(drivingIntervalMinutes = 0)))
    }

    @Test
    fun `low battery flag follows the 20 percent threshold`() {
        manager.updateBattery(19)
        assertTrue(manager.isLowBattery())
        manager.updateBattery(20)
        assertFalse(manager.isLowBattery())
    }

    @Test
    fun `an active live-view lease pulls the interval to the live cadence`() {
        manager.updateMotionState(MotionState.STATIONARY)
        assertEquals(15 * 60_000L, manager.getIntervalMillis(settings))
        liveViewRegistry.grant("viewer-pubkey")
        assertTrue(manager.isLiveViewActive(allowBoost = true))
        assertEquals(LIVE_VIEW_RELAXED_INTERVAL_MS, manager.getIntervalMillis(settings))
        manager.updateMotionState(MotionState.WALKING)
        assertEquals(LIVE_VIEW_INTERVAL_MS, manager.getIntervalMillis(settings))
    }

    @Test
    fun `a possible departure lifts the stationary live limit`() {
        manager.updateMotionState(MotionState.STATIONARY)
        assertEquals(LIVE_VIEW_INTERVAL_MS, manager.liveIntervalMillis(settings, maybeDeparting = true))
    }

    @Test
    fun `battery saver slows live view but not the regular cadence or sos`() {
        manager.updateMotionState(MotionState.DRIVING)
        manager.updatePowerSaving(true)
        assertEquals(2 * 60_000L, manager.getIntervalMillis(settings))
        liveViewRegistry.grant("viewer")
        assertEquals(LIVE_VIEW_RELAXED_INTERVAL_MS, manager.getIntervalMillis(settings))
        assertEquals(LIVE_VIEW_RELAXED_INTERVAL_MS, manager.liveIntervalMillis(settings, maybeDeparting = true))
        manager.setSosMode(enabled = true)
        assertEquals(15_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `a slower chosen live interval is kept while still`() {
        manager.updateMotionState(MotionState.STATIONARY)
        liveViewRegistry.grant("viewer")
        assertEquals(30_000L, manager.getIntervalMillis(settings.copy(liveUpdateIntervalSeconds = 30)))
    }

    @Test
    fun `sos outranks live view`() {
        liveViewRegistry.grant("viewer-pubkey")
        manager.setSosMode(enabled = true)
        assertEquals(15_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `low battery suppresses live view to protect the battery`() {
        liveViewRegistry.grant("viewer-pubkey")
        manager.updateBattery(15)
        assertFalse(manager.isLiveViewActive(allowBoost = true))
        assertEquals(30 * 60_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `an expired live-view lease no longer boosts`() {
        manager.updateMotionState(MotionState.STATIONARY)
        liveViewRegistry.grant("viewer-pubkey", leaseMs = 0L)
        assertFalse(manager.isLiveViewActive(allowBoost = true))
        assertEquals(15 * 60_000L, manager.getIntervalMillis(settings))
    }

    @Test
    fun `cadence interval ignores live view so history keeps the configured cadence`() {
        manager.updateMotionState(MotionState.DRIVING)
        liveViewRegistry.grant("viewer")
        assertEquals(LIVE_VIEW_INTERVAL_MS, manager.getIntervalMillis(settings))
        assertEquals(2 * 60_000L, manager.cadenceIntervalMillis(settings))
    }

    @Test
    fun `cadence interval follows low battery`() {
        manager.updateMotionState(MotionState.DRIVING)
        manager.updateBattery(10)
        assertEquals(30 * 60_000L, manager.cadenceIntervalMillis(settings))
    }

    @Test
    fun `live viewers lists only contacts with an unexpired lease`() {
        liveViewRegistry.grant("watching")
        liveViewRegistry.grant("left", leaseMs = 0L)
        assertEquals(setOf("watching"), manager.liveViewers())
    }

    @Test
    fun `live view uses the chosen live update interval`() {
        manager.updateMotionState(MotionState.DRIVING)
        liveViewRegistry.grant("viewer")
        assertEquals(15_000L, manager.getIntervalMillis(settings.copy(liveUpdateIntervalSeconds = 15)))
        assertEquals(30_000L, manager.getIntervalMillis(settings.copy(liveUpdateIntervalSeconds = 30)))
    }

    @Test
    fun `an unsupported live update interval falls back to the fastest option`() {
        liveViewRegistry.grant("viewer")
        assertEquals(LIVE_VIEW_INTERVAL_MS, manager.getIntervalMillis(settings.copy(liveUpdateIntervalSeconds = 7)))
    }

    @Test
    fun `live interval constants match the selectable options`() {
        assertEquals(LIVE_VIEW_INTERVAL_MS, LIVE_UPDATE_INTERVAL_OPTIONS_S.min() * 1000L)
        assertEquals(MAX_LIVE_VIEW_INTERVAL_MS, LIVE_UPDATE_INTERVAL_OPTIONS_S.max() * 1000L)
    }

    @Test
    fun `a new viewer bumps the new-viewer event but a refresh does not`() {
        val start = liveViewRegistry.newViewerEvents.value
        liveViewRegistry.grant("sam")
        assertEquals(start + 1, liveViewRegistry.newViewerEvents.value)
        liveViewRegistry.grant("sam")
        assertEquals(start + 1, liveViewRegistry.newViewerEvents.value)
        liveViewRegistry.grant("alex")
        assertEquals(start + 2, liveViewRegistry.newViewerEvents.value)
    }

    @Test
    fun `a viewer is active only while the viewer's lease is unexpired`() {
        assertFalse("sam" in liveViewRegistry.activeViewers())
        liveViewRegistry.grant("sam")
        assertTrue("sam" in liveViewRegistry.activeViewers())
        liveViewRegistry.grant("alex", leaseMs = 0L)
        assertFalse("alex" in liveViewRegistry.activeViewers())
    }

    @Test
    fun `viewersFlow emits the current viewers and an empty set when nobody watches`() {
        kotlinx.coroutines.runBlocking {
            assertEquals(emptySet<String>(), liveViewRegistry.viewersFlow().first())
            liveViewRegistry.grant("sam")
            assertEquals(setOf("sam"), liveViewRegistry.viewersFlow().first())
        }
    }

    @Test
    fun `revoking the only viewer ends live mode at once`() {
        liveViewRegistry.grant("viewer-pubkey")
        assertTrue(manager.isLiveViewActive(allowBoost = true))
        liveViewRegistry.revoke("viewer-pubkey")
        assertFalse(manager.isLiveViewActive(allowBoost = true))
        assertEquals(manager.cadenceIntervalMillis(settings), manager.getIntervalMillis(settings))
    }

    @Test
    fun `revoking one viewer keeps another's live session`() {
        liveViewRegistry.grant("a")
        liveViewRegistry.grant("b")
        liveViewRegistry.revoke("a")
        assertEquals(setOf("b"), liveViewRegistry.activeViewers())
    }

    @Test
    fun `a pulse landing early waits out the rest of the cadence`() {
        // Last cadence heartbeat at t=100s, cadence 5 min, live session ended at t=160s.
        assertEquals(240_000L, remainingCadenceMs(100_000L, 160_000L, 300_000L))
    }

    @Test
    fun `a due or overdue cadence pulse goes out immediately`() {
        assertEquals(0L, remainingCadenceMs(100_000L, 400_000L, 300_000L))
        assertEquals(0L, remainingCadenceMs(100_000L, 900_000L, 300_000L))
    }

    @Test
    fun `no cadence heartbeat yet means none is pending`() {
        assertEquals(0L, remainingCadenceMs(0L, 5_000L, 300_000L))
    }

    @Test
    fun `the next regular pulse is not timed from a live one`() {
        // Last regular heartbeat at t=100s, last live pulse at t=160s, and then the contact stopped watching.
        assertEquals(100_000L, pulseAnchorMs(160_000L, 100_000L, liveView = false))
        assertEquals(160_000L, pulseAnchorMs(160_000L, 100_000L, liveView = true))
        assertEquals(160_000L, pulseAnchorMs(160_000L, 0L, liveView = false))
    }
}

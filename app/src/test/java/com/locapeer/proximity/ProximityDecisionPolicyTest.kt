package com.locapeer.proximity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityDecisionPolicyTest {

    private val radius = 500.0
    private val now = 1_700_000_000_000L
    private val cooldown = 10 * 60_000L

    private fun decide(
        distance: Double,
        wasNearby: Boolean?,
        uncertainty: Double = 0.0,
        announce: Boolean = false,
        lastNotifiedAtMs: Long = 0L,
        scheduleActive: Boolean = true,
        travel: Double = 0.0
    ) = ProximityDecisionPolicy.decide(
        distanceMetres = distance,
        radiusMetres = radius,
        uncertaintyMetres = uncertainty,
        wasNearby = wasNearby,
        announce = announce,
        lastNotifiedAtMs = lastNotifiedAtMs,
        nowMs = now,
        cooldownMs = cooldown,
        scheduleActive = scheduleActive,
        travelMetres = travel
    )

    @Test
    fun `first observation seeds silently`() {
        // No stored state (startup): record inside, but never ring for a visit that
        // was already in progress before the engine observed anything.
        val decision = decide(distance = 100.0, wasNearby = null)

        assertEquals(true, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `first observation outside seeds outside`() {
        val decision = decide(distance = 5_000.0, wasNearby = null)

        assertEquals(false, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `entry from outside notifies once`() {
        val decision = decide(distance = 100.0, wasNearby = false)

        assertEquals(true, decision.nearby)
        assertTrue(decision.notify)
        assertEquals(now, decision.notifiedAtMs)
    }

    @Test
    fun `staying inside does not notify again`() {
        val decision = decide(
            distance = 200.0,
            wasNearby = true,
            lastNotifiedAtMs = now - cooldown - 1
        )

        assertEquals(true, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `exit past radius plus buffer re-arms without notifying`() {
        // radius 500 + the 100 m minimum buffer = 600 m; 700 m is a real exit.
        val decision = decide(distance = 700.0, wasNearby = true)

        assertEquals(false, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `inside the hysteresis band still counts as inside`() {
        val decision = decide(distance = 550.0, wasNearby = true)

        assertEquals(true, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `re-entry after an exit notifies again`() {
        val exit = decide(distance = 700.0, wasNearby = true)
        assertEquals(false, exit.nearby)

        val reEntry = decide(
            distance = 100.0,
            wasNearby = exit.nearby,
            lastNotifiedAtMs = now - cooldown - 1
        )

        assertEquals(true, reEntry.nearby)
        assertTrue(reEntry.notify)
    }

    @Test
    fun `cooldown suppresses an arrival but still records inside`() {
        val decision = decide(
            distance = 100.0,
            wasNearby = false,
            lastNotifiedAtMs = now - cooldown + 1
        )

        assertEquals(true, decision.nearby)
        assertFalse(decision.notify)
        assertEquals(now - cooldown + 1, decision.notifiedAtMs)
    }

    @Test
    fun `a notification stamped in the future does not silence the arrival`() {
        // The device clock moved back after the last alert. Reading the gap as negative kept
        // `now - last < cooldown` true until the wall clock caught up, so every arrival in
        // between was silent - a one-hour jump silenced an hour of alerts.
        val decision = decide(
            distance = 100.0,
            wasNearby = false,
            lastNotifiedAtMs = now + 60 * 60_000L
        )

        assertTrue(decision.notify)
        assertEquals(now, decision.notifiedAtMs)
    }

    @Test
    fun `a corrupt notification time is not a cooldown`() {
        assertTrue(decide(distance = 100.0, wasNearby = false, lastNotifiedAtMs = -1L).notify)
        // Zero means "never notified", so it cannot suppress anything either.
        assertTrue(decide(distance = 100.0, wasNearby = false, lastNotifiedAtMs = 0L).notify)
    }

    @Test
    fun `the cooldown ends exactly at its length`() {
        assertFalse(
            decide(distance = 100.0, wasNearby = false, lastNotifiedAtMs = now - cooldown + 1).notify
        )
        assertTrue(
            decide(distance = 100.0, wasNearby = false, lastNotifiedAtMs = now - cooldown).notify
        )
    }

    @Test
    fun `inactive schedule records the visit without notifying`() {
        val decision = decide(distance = 100.0, wasNearby = false, scheduleActive = false)

        assertEquals(true, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `re-enabled alert announces the visit already in progress`() {
        val decision = decide(
            distance = 100.0,
            wasNearby = true,
            announce = true,
            lastNotifiedAtMs = now - cooldown - 1
        )

        assertEquals(true, decision.nearby)
        assertTrue(decision.notify)
    }

    @Test
    fun `uncertainty wider than the radius cannot confirm a new entry`() {
        // 100 m away, but ±2 km of uncertainty: this reading can't decide, so the
        // prior outside state is kept and no alert fires.
        val decision = decide(distance = 100.0, wasNearby = false, uncertainty = 2_000.0)

        assertNull(decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `provably nearby survives a wide uncertainty`() {
        // Even at full uncertainty (+100 m) the peer is inside the 500 m radius.
        val decision = decide(distance = 50.0, wasNearby = false, uncertainty = 100.0)

        assertEquals(true, decision.nearby)
        assertTrue(decision.notify)
    }

    @Test
    fun `a late reading the peer could have left behind does not ring`() {
        // Four minutes late at walking drift: 360 m of possible travel. The total uncertainty
        // still fits the 500 m radius, which used to be enough to ring.
        val decision = decide(distance = 300.0, wasNearby = false, uncertainty = 390.0, travel = 360.0)

        assertNull(decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `a late reading that is still inside after any travel rings`() {
        assertTrue(decide(distance = 100.0, wasNearby = false, uncertainty = 390.0, travel = 360.0).notify)
    }

    @Test
    fun `a prompt reading near the edge still rings`() {
        // Accuracy alone does not hold an arrival back while it fits the radius.
        assertTrue(decide(distance = 480.0, wasNearby = false, uncertainty = 45.0, travel = 7.5).notify)
    }

    @Test
    fun `own fix older than the passive window plus cache reuse is stale`() {
        assertTrue(isOwnFixFresh(MAX_OWN_FIX_AGE_MS))
        assertFalse(isOwnFixFresh(MAX_OWN_FIX_AGE_MS + 1))
        // A fix timestamped in the future (clock skew) is never treated as stale.
        assertTrue(isOwnFixFresh(-1_000))
    }

    @Test
    fun `persisted peer state round-trips`() {
        for (state in listOf(
            ProximityPeerState(nearby = true, lastNotifiedAtMs = 1_700_000_000_123L),
            ProximityPeerState(nearby = false, lastNotifiedAtMs = 0L)
        )) {
            assertEquals(state, decodeProximityPeerState(encodeProximityPeerState(state)))
        }
    }

    @Test
    fun `unrecognised persisted state decodes as absent`() {
        assertNull(decodeProximityPeerState(null))
        assertNull(decodeProximityPeerState(""))
        assertNull(decodeProximityPeerState("maybe:123"))
        assertNull(decodeProximityPeerState("1:not-a-number"))
        assertNull(decodeProximityPeerState("1:2:3"))
    }

    @Test
    fun `an alert switched back on does not report a peer just past the radius`() {
        // 550 m is within the buffer of a 500 m alert, but "nearby" dates from before it was off.
        val decision = decide(distance = 550.0, wasNearby = true, announce = true)

        assertEquals(false, decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `an alert switched back on waits for a reading that can tell`() {
        val decision = decide(distance = 100.0, wasNearby = true, uncertainty = 900.0, announce = true)

        assertNull(decision.nearby)
        assertFalse(decision.notify)
    }

    @Test
    fun `a first look that could be wrong about the radius decides nothing`() {
        // 700 m away give or take 300 m: the peer may be inside the 500 m radius.
        assertNull(decide(distance = 700.0, wasNearby = null, uncertainty = 300.0).nearby)
        assertNull(decide(distance = 700.0, wasNearby = true, uncertainty = 300.0, announce = true).nearby)
        assertEquals(false, decide(distance = 900.0, wasNearby = null, uncertainty = 300.0).nearby)
        // Once seen outside, the same reading changes nothing.
        assertEquals(false, decide(distance = 700.0, wasNearby = false, uncertainty = 300.0).nearby)
    }
}

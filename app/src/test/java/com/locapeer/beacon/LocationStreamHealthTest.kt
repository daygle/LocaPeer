package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationStreamHealthTest {
    private val stream = LocationStreamHealth()

    @Test fun silentRequestsRecoverEvenIfMotionChangesKeepReconfiguringThem() {
        stream.requested(0)
        stream.requested(240_000)
        assertFalse(stream.recoverIfDue(299_999))
        assertTrue(stream.recoverIfDue(300_000))
        assertFalse(stream.recoverIfDue(300_000))
        assertTrue(stream.recoverIfDue(600_000))
    }

    @Test fun repeatedCachedLocationsCannotKeepTheSubscriptionAlive() {
        stream.requested(0)
        stream.observed(10_000, 11_000)
        stream.observed(10_000, 250_000)
        stream.observed(9_000, 260_000)
        assertTrue(stream.recoverIfDue(310_000))
        stream.observed(10_000, 320_000)
        assertEquals(290_000L, stream.delayMs(320_000))
    }

    @Test fun freshStationaryEvidenceKeepsTheSubscriptionHealthy() {
        stream.requested(0)
        for (i in 1..20) {
            val now = i * 120_000L
            stream.observed(now, now)
            assertFalse(stream.recoverIfDue(now))
        }
    }

    @Test fun asyncFailureBacksOffUntilAFreshReadingArrives() {
        assertTrue(stream.failed(stream.requested(0), 0))
        assertTrue(stream.recoverIfDue(30_000))
        assertTrue(stream.failed(stream.requested(30_000), 30_000))
        assertEquals(60_000L, stream.delayMs(30_000))
        stream.observed(40_000, 40_000)
        assertTrue(stream.failed(stream.requested(41_000), 41_000))
        assertEquals(30_000L, stream.delayMs(41_000))
    }

    @Test fun oldRequestsAndSuspendedWindowsCannotTriggerRecovery() {
        val previous = stream.requested(0)
        val current = stream.requested(1)
        assertFalse(stream.failed(previous, 2))
        stream.stop()
        assertFalse(stream.failed(current, 3))
        stream.observed(4, 4)
        assertNull(stream.delayMs(5))
        assertFalse(stream.recoverIfDue(400_000))
    }
}

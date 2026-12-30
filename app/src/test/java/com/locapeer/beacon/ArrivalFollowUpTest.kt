package com.locapeer.beacon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrivalFollowUpTest {
    private val now = 1_000_000L

    private fun arrived(accuracyM: Float, shared: Boolean = true) =
        ArrivalFollowUp().apply { onArrival(accuracyM, shared, now) }

    private fun ArrivalFollowUp.improved(accuracyM: Float, shareable: Boolean = true, afterMs: Long = 10_000L) =
        improvesOn(accuracyM, shareable, now + afterMs)

    @Test
    fun `without an arrival no fix is a follow-up`() {
        assertFalse(ArrivalFollowUp().improved(5f))
    }

    @Test
    fun `a coarse arrival is sent again once its error has halved`() {
        val followUp = arrived(80f)
        assertFalse(followUp.improved(41f))
        assertTrue(followUp.improved(40f))
    }

    @Test
    fun `each one sent is the arrival to improve on`() {
        val followUp = arrived(80f)
        followUp.onArrival(40f, shared = true, now + 10_000L)
        assertFalse(followUp.improved(30f))
        assertTrue(followUp.improved(20f))
        followUp.onArrival(20f, shared = true, now + 20_000L)
        assertFalse(followUp.improved(3f))
    }

    @Test
    fun `a sharp arrival is not sent again`() {
        assertFalse(arrived(25f).improved(3f))
    }

    @Test
    fun `an arrival too coarse to share goes out with the first shareable fix`() {
        val followUp = arrived(150f, shared = false)
        assertFalse(followUp.improved(120f, shareable = false))
        assertTrue(followUp.improved(95f))
    }

    @Test
    fun `it ends after five minutes or when the device moves`() {
        assertTrue(arrived(80f).improved(10f, afterMs = 5 * 60_000L))
        assertFalse(arrived(80f).improved(10f, afterMs = 5 * 60_000L + 1))
        assertFalse(arrived(80f).apply { cancel() }.improved(10f))
    }
}

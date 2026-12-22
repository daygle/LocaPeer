package com.locapeer.subscriber

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeenArrivalsTest {
    private val arrived = SeenArrival("a", area = 1, createdAt = 100)
    private val left = SeenArrival("b", area = 1, createdAt = 200)

    @Test
    fun `a repeated arrival is not shown again`() {
        assertTrue(isNewArrival(emptyList(), arrived))
        assertFalse(isNewArrival(listOf(arrived), arrived))
    }

    @Test
    fun `an arrival delivered after the departure does not replace it`() {
        assertFalse(isNewArrival(listOf(left), arrived))
        assertTrue(isNewArrival(listOf(left), arrived.copy(area = 2)))
        assertTrue(isNewArrival(listOf(arrived), left))
    }

    @Test
    fun `a damaged record is skipped`() {
        assertEquals(listOf(arrived), parseSeenArrivals("a:1:100,junk,b:x:1,,c:1:y"))
        assertEquals(emptyList<SeenArrival>(), parseSeenArrivals(null))
    }

    @Test
    fun `the sender's time is only used when it fits the event`() {
        val sentSec = 1_700_000_000L
        val sentMs = sentSec * 1000
        assertEquals(sentMs - 120_000, arrivalTimeMs(sentMs - 120_000, sentSec))
        assertEquals(sentMs, arrivalTimeMs(sentMs - 86_400_000, sentSec))
        assertEquals(sentMs, arrivalTimeMs(sentMs + 86_400_000, sentSec))
        assertEquals(sentMs, arrivalTimeMs(Long.MIN_VALUE, sentSec))
    }
}

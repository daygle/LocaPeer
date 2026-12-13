package com.locapeer.util

import org.junit.Assert.assertEquals
import org.junit.Test

class RemainingTimeTest {
    @Test
    fun roundsOnlyPartialMinutesUp() {
        assertEquals("-", DisplayFormat.humanizeRemaining(0))
        assertEquals("1m", DisplayFormat.humanizeRemaining(1))
        assertEquals("1m", DisplayFormat.humanizeRemaining(60))
        assertEquals("2m", DisplayFormat.humanizeRemaining(61))
        assertEquals("1h 0m", DisplayFormat.humanizeRemaining(3599))
        assertEquals("1d 0m", DisplayFormat.humanizeRemaining(86400))
    }
}

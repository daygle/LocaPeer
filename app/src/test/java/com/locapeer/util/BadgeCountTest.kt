package com.locapeer.util

import org.junit.Assert.assertEquals
import org.junit.Test

class BadgeCountTest {
    @Test fun `large counts are cut`() =
        assertEquals(listOf("1", "99", "99+", "99+"), listOf(1, 99, 100, 5_000).map(::badgeCount))
}

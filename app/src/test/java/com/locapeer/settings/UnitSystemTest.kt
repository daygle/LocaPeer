package com.locapeer.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnitSystemTest {
    @Test
    fun `every preset is recognised from its own units`() {
        UnitSystem.entries.forEach {
            assertEquals(it, UnitSystem.from(it.imperialSpeed, it.imperialDistance, it.imperialElevation))
        }
    }

    @Test
    fun `a mix from the old separate settings matches no preset and shows its symbols`() {
        assertNull(UnitSystem.from(imperialSpeed = false, imperialDistance = false, imperialElevation = true))
        assertEquals("km/h · m/km · ft", unitSymbols(false, false, true))
    }
}

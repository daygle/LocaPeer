package com.locapeer.history

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class CoordinatesTextTest {
    @Test fun `coordinates use a decimal point in every language`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("48.12345°, -11.54321°", coordinatesText(48.12345, -11.54321))
        } finally {
            Locale.setDefault(before)
        }
    }
}

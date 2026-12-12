package com.locapeer.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceSetTest {
    @Test
    fun preservesFirstOccurrenceOrderAndSkipsBlankEntries() {
        val values = parsePreferenceSet(",b,a,  ,b,, c ,a,")
        assertEquals(listOf("b", "a", " c "), values.toList())
    }

    @Test
    fun editsDoNotAffectOtherEmptySets() {
        val values = parsePreferenceSet("")
        values.add("first")
        assertEquals(listOf("first"), values.toList())
        assertEquals(emptySet<String>(), parsePreferenceSet(""))
    }
}

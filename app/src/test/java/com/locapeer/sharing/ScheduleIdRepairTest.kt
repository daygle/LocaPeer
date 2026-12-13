package com.locapeer.sharing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleIdRepairTest {
    @Test fun repeatedReadsKeepRepairedIdsStableAndUnique() {
        val raw = """[{"id":"a"},{"id":" a "},{"id":" "},{"id":""},{"id":"b"}]"""
        val ids = raw.toScheduleRules().map { it.id }
        assertEquals(5, ids.toSet().size)
        assertTrue(ids.none { it.isBlank() })
        assertEquals("a", ids.first())
        assertEquals("b", ids.last())
        assertEquals(ids, raw.toScheduleRules().map { it.id })
    }
}

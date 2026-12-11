package com.locapeer.sharing

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleRuleParsingTest {

    private fun json(rules: List<ScheduleRule>): String = Json.encodeToString(rules)

    @Test
    fun `a stored minute outside the day is brought into it`() {
        val parsed = json(listOf(ScheduleRule(id = "a", startMinute = 5_000, endMinute = -30)))
            .toScheduleRules()
        assertEquals(1, parsed.size)
        assertEquals(1_439, parsed.single().startMinute)
        assertEquals(0, parsed.single().endMinute)
        // Still a start-after-end rule: it stays a wrap-around window, as written.
        assertTrue(parsed.single().startMinute > parsed.single().endMinute)
    }

    @Test
    fun `a stored day mask keeps only the seven days the matcher reads`() {
        val parsed = json(listOf(ScheduleRule(id = "a", days = 0b111111111111)))
            .toScheduleRules()
        assertEquals(0b1111111, parsed.single().days)
    }

    @Test
    fun `every stored rule is kept, however many there are`() {
        // The editor saves what the user sees, so a rule dropped here would show on screen and
        // never run.
        val many = (1..200).map { ScheduleRule(id = "r$it") }
        val parsed = json(many).toScheduleRules()
        assertEquals(200, parsed.size)
        assertEquals("r1", parsed.first().id)
        assertEquals("r200", parsed.last().id)
    }

    @Test
    fun `a stored label is trimmed and bounded`() {
        val parsed = json(listOf(ScheduleRule(id = "a", label = "  " + "n".repeat(500) + "  ")))
            .toScheduleRules()
        assertEquals("n".repeat(100), parsed.single().label)
    }

    @Test
    fun `unreadable json is an empty schedule`() {
        assertTrue("not json".toScheduleRules().isEmpty())
        assertTrue("".toScheduleRules().isEmpty())
    }
}

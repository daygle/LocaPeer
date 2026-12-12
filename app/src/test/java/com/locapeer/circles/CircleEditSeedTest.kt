package com.locapeer.circles

import com.locapeer.data.entity.CircleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The editor fills its fields from two queries. The circle row can load before the member list,
 * and seeding from the placeholder empty list showed a circle with members as empty - a save
 * from that state removed every member and sent each of them a disband notice.
 */
class CircleEditSeedTest {

    private val circle = CircleEntity(id = "c1", name = "Weekend", creatorPubkey = "aa")

    @Test
    fun `a circle whose members have not loaded does not seed`() {
        assertNull(circleEditSeed(isEdit = true, alreadySeeded = false, circle = circle, members = null))
    }

    @Test
    fun `a loaded empty member list seeds an empty set`() {
        val seed = circleEditSeed(isEdit = true, alreadySeeded = false, circle = circle, members = emptyList())
        assertEquals("Weekend", seed?.name)
        assertEquals(emptySet<String>(), seed?.members)
    }

    @Test
    fun `a loaded circle seeds its name and members`() {
        val seed = circleEditSeed(
            isEdit = true, alreadySeeded = false, circle = circle, members = listOf("bb", "cc", "bb")
        )
        assertEquals("Weekend", seed?.name)
        assertEquals(setOf("bb", "cc"), seed?.members)
    }

    @Test
    fun `members without a circle do not seed`() {
        assertNull(circleEditSeed(isEdit = true, alreadySeeded = false, circle = null, members = listOf("bb")))
    }

    @Test
    fun `creating a new circle never seeds`() {
        assertNull(circleEditSeed(isEdit = false, alreadySeeded = false, circle = circle, members = listOf("bb")))
    }

    @Test
    fun `an already seeded editor keeps the user's edits`() {
        assertNull(circleEditSeed(isEdit = true, alreadySeeded = true, circle = circle, members = listOf("bb")))
    }
}

package com.locapeer.circles

import com.locapeer.data.entity.CircleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `editing waits for the seed`() {
        assertFalse(circleEditEnabled(isEdit = true, seeded = false, ownerMayEdit = true))
    }

    @Test
    fun `an owner edits once the seed has landed`() {
        assertTrue(circleEditEnabled(isEdit = true, seeded = true, ownerMayEdit = true))
    }

    @Test
    fun `a member never edits, seeded or not`() {
        assertFalse(circleEditEnabled(isEdit = true, seeded = true, ownerMayEdit = false))
    }

    @Test
    fun `creating a circle never waits`() {
        assertTrue(circleEditEnabled(isEdit = false, seeded = false, ownerMayEdit = true))
    }

    @Test
    fun `an owner is never told they may only look while the circle or their key loads`() {
        assertEquals(CircleEditAccess.LOADING, circleEditAccess(true, circle = null, myPubkey = "aa", ownerMayEdit = false))
        assertEquals(CircleEditAccess.LOADING, circleEditAccess(true, circle, myPubkey = "", ownerMayEdit = false))
        assertEquals(CircleEditAccess.EDIT, circleEditAccess(true, circle, myPubkey = "aa", ownerMayEdit = true))
        assertEquals(CircleEditAccess.VIEW_ONLY, circleEditAccess(true, circle, myPubkey = "bb", ownerMayEdit = false))
        assertEquals(CircleEditAccess.EDIT, circleEditAccess(false, circle = null, myPubkey = "", ownerMayEdit = true))
    }

    @Test
    fun `a circle everyone has left can still be renamed`() {
        assertTrue(circleEditSavable(isEdit = true, name = "New", selected = emptySet(), currentMembers = emptyList()))
    }

    @Test
    fun `a circle is not saved with nobody in it otherwise`() {
        assertFalse(circleEditSavable(isEdit = false, name = "New", selected = emptySet(), currentMembers = emptyList()))
        assertFalse(circleEditSavable(isEdit = true, name = "New", selected = emptySet(), currentMembers = listOf("bb")))
        assertFalse(circleEditSavable(isEdit = true, name = "New", selected = emptySet(), currentMembers = null))
    }

    @Test
    fun `a circle needs a name`() {
        assertTrue(circleEditSavable(isEdit = false, name = "New", selected = setOf("bb"), currentMembers = emptyList()))
        assertFalse(circleEditSavable(isEdit = false, name = " ", selected = setOf("bb"), currentMembers = emptyList()))
    }
}

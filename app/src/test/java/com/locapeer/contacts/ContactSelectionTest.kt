package com.locapeer.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A bulk action must only touch rows the user can see when they confirm it. Selecting all with
 * no query and then narrowing the list used to leave the hidden contacts in the confirmation
 * count and in the removal loop.
 */
class ContactSelectionTest {

    @Test
    fun `select all covers every visible row`() {
        assertTrue(ContactSelection.allVisibleSelected(setOf("a", "b", "c"), setOf("a", "b")))
        assertFalse(ContactSelection.allVisibleSelected(setOf("a"), setOf("a", "b")))
    }

    @Test
    fun `an empty screen has nothing to select`() {
        assertFalse(ContactSelection.allVisibleSelected(emptySet(), emptySet()))
        assertFalse(ContactSelection.allVisibleSelected(setOf("gone"), emptySet()))
    }

    @Test
    fun `a filter change after select-all leaves only the visible rows actionable`() {
        // Select-all with no query, then a search narrows the list to one row.
        val selected = setOf("a", "b", "c")
        val visibleAfterSearch = setOf("a")
        assertEquals(setOf("a"), ContactSelection.actionable(selected, visibleAfterSearch))
    }

    @Test
    fun `a selection whose rows are all filtered out is not actionable`() {
        assertTrue(ContactSelection.actionable(setOf("a", "b"), emptySet()).isEmpty())
    }

    @Test
    fun `rows selected under the current filter stay actionable`() {
        assertEquals(
            setOf("a", "b"),
            ContactSelection.actionable(setOf("a", "b"), setOf("a", "b", "c"))
        )
    }
}

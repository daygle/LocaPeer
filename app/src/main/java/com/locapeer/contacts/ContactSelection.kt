package com.locapeer.contacts

/**
 * Selection rules for the contacts list, kept pure so they can be tested without Compose.
 *
 * A bulk action must only ever touch a row the user can see when they confirm it. The
 * selection can be older than the current filter - select-all runs unsearched, then a query
 * narrows the list, and the search field stays editable while it animates out - so the action
 * set is the intersection of what is selected and what is visible now.
 */
internal object ContactSelection {

    /** True when every row on screen is selected (and there is at least one). */
    fun allVisibleSelected(selectedIds: Set<String>, visibleIds: Set<String>): Boolean =
        visibleIds.isNotEmpty() && selectedIds.containsAll(visibleIds)

    /** The selected ids a bulk action may use: those still visible under the current filter. */
    fun actionable(selectedIds: Set<String>, visibleIds: Set<String>): Set<String> =
        selectedIds.intersect(visibleIds)
}

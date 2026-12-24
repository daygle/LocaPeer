package com.locapeer.nostr

// What to ask a relay for next when it has no cursors, or after it was disconnected.

/**
 * The filter for the catch-up page after one from a relay without cursors: the same request
 * with NIP-01 `until` at [oldestCreatedAt], the oldest event that page delivered. Null when
 * nothing was delivered or paging would not move further back, so a relay that keeps returning
 * the same second cannot loop.
 */
internal fun legacyNextPage(filter: NostrFilter, oldestCreatedAt: Long): NostrFilter? {
    if (oldestCreatedAt == Long.MAX_VALUE || oldestCreatedAt < (filter.since ?: 0L)) return null
    val previous = filter.until
    if (previous != null && oldestCreatedAt >= previous) return null
    return filter.copy(until = oldestCreatedAt)
}

/**
 * The filter for a continuation. An unreadable [cursor] or one that cannot lead further back
 * falls back to requesting the next page by date (see
 * [legacyNextPage]), from the oldest event so far. Null when that leads no further back either.
 */
internal fun cursorNextPage(filter: NostrFilter, cursor: HistoryCursor?, oldestCreatedAt: Long): NostrFilter? {
    val previous = filter.historyPage?.before
    if (cursor != null && cursor.hasValidId() &&
        cursor.createdAt in (filter.since ?: 0L)..(filter.until ?: Long.MAX_VALUE) &&
        (previous == null || cursor.isBefore(previous))
    ) return filter.copy(historyPage = HistoryPage(cursor))
    return legacyNextPage(filter.copy(historyPage = HistoryPage()), oldestCreatedAt)
}

/**
 * How far before a relay's resume point a live subscription asks again: gift wraps are dated up
 * to [GIFT_WRAP_MAX_BACKDATE_S] early, and a sender's clock may run a few minutes behind ours.
 */
internal const val LIVE_RESUME_MARGIN_S = 300L

/**
 * [filter] as re-sent to a relay that had delivered everything up to [resumeAtSec]: its `since`
 * moved up to that point, less the backdating window and [LIVE_RESUME_MARGIN_S]. Unchanged when
 * there is no resume point, or the filter has no `since` to move.
 */
internal fun resumedLiveFilter(filter: NostrFilter, resumeAtSec: Long?): NostrFilter {
    val since = filter.since ?: return filter
    resumeAtSec ?: return filter
    return filter.copy(since = maxOf(since, resumeAtSec - GIFT_WRAP_MAX_BACKDATE_S - LIVE_RESUME_MARGIN_S))
}

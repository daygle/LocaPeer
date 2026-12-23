package com.locapeer.util

private const val MAX_BADGE_COUNT = 99

/** The number in a badge, cut to "99+" so that it always fits. */
internal fun badgeCount(count: Int): String = if (count > MAX_BADGE_COUNT) "$MAX_BADGE_COUNT+" else "$count"

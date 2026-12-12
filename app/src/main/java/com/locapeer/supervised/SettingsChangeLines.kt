package com.locapeer.supervised

/** Lines a settings-change notification shows at most: two full summaries. */
internal const val MAX_SETTINGS_CHANGE_LINES = 16

/**
 * The lines a device's settings-change notification shows after another summary arrived.
 *
 * One summary carries at most eight entries, and the supervisor renders each summary as one
 * notification that REPLACES the previous one for that device. A burst larger than eight entries
 * therefore arrives as several summaries, and without this merge only the last one stayed
 * visible, hiding the changes the earlier summaries carried. Newest lines last, bounded so the
 * notification stays readable.
 */
internal fun mergeSettingsChangeLines(
    alreadyShown: List<String>?,
    arriving: List<String>,
    maxLines: Int = MAX_SETTINGS_CHANGE_LINES,
): List<String> {
    val merged = alreadyShown.orEmpty() + arriving
    return if (merged.size > maxLines) merged.takeLast(maxLines) else merged
}

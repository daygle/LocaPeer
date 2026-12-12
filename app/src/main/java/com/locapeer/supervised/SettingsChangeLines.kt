package com.locapeer.supervised

import java.util.Locale

internal const val MAX_SETTINGS_CHANGE_LINES = 16
private const val SETTINGS_CHANGE_MERGE_WINDOW_MS = 10 * 60_000L

/** Keep the count separate so the omission indicator never displaces a change. */
internal data class SettingsChangeLines(
    val lines: List<String>,
    val omitted: Int,
    val updatedAtMs: Long,
) {
    fun notificationText(locale: Locale): String {
        val text = lines.joinToString("\n")
        return if (omitted == 0) text else String.format(locale, "+%d …\n%s", omitted, text)
    }
}

/** Each device has its own rolling window. Retain only its most recent changes. */
internal fun mergeSettingsChangeLines(
    previous: SettingsChangeLines?,
    arriving: List<String>,
    nowMs: Long,
): SettingsChangeLines {
    val recent = previous?.takeIf { nowMs - it.updatedAtMs in 0L..SETTINGS_CHANGE_MERGE_WINDOW_MS }
    val combined = recent?.lines.orEmpty() + arriving
    val visible = combined.takeLast(MAX_SETTINGS_CHANGE_LINES)
    return SettingsChangeLines(
        lines = visible,
        omitted = (recent?.omitted ?: 0) + (combined.size - visible.size),
        updatedAtMs = nowMs,
    )
}

package com.locapeer.supervised

import android.content.Context
import com.locapeer.R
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

/** The notification line for one change. Some areas concern no contact, so their text takes no name;
 *  a line that needs a name it did not get falls back to the general one. */
internal fun settingsChangeLine(context: Context, area: String, peerName: String?): String {
    val name = peerName?.takeIf { it.isNotBlank() }
    val named = when (area) {
        SupervisionChangeReporter.Areas.GLOBAL_SCHEDULE -> return context.getString(R.string.change_schedule)
        SupervisionChangeReporter.Areas.TEMP_SHARE_END -> return context.getString(R.string.change_temp_end)
        SupervisionChangeReporter.Areas.PAUSE -> R.string.change_pause
        SupervisionChangeReporter.Areas.RESUME -> R.string.change_resume
        SupervisionChangeReporter.Areas.PRECISION -> R.string.change_precision
        SupervisionChangeReporter.Areas.ROLE -> R.string.change_role
        SupervisionChangeReporter.Areas.TEMP_SHARE_START -> R.string.change_temp_start
        SupervisionChangeReporter.Areas.SOS_CONTACT -> R.string.change_sos
        SupervisionChangeReporter.Areas.SCHEDULE_PEER -> R.string.change_schedule_peer
        else -> null
    }
    return if (named != null && name != null) context.getString(named, name)
        else context.getString(R.string.change_generic)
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

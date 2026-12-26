package com.locapeer.util

import android.content.Context
import android.icu.text.RelativeDateTimeFormatter
import android.icu.util.ULocale
import android.text.format.DateFormat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Process-wide cache of display-formatting preferences (speed units and 12/24-hour clock).
 *
 * These preferences are read from many synchronous formatters scattered across screens and
 * view models (list rows, map popups, "last seen" labels, notification text). Threading the
 * values through every call site would be invasive, so instead the holder is populated once
 * from [com.locapeer.settings.AppPreferences] in the Application and read directly wherever a
 * value is formatted. It is read-mostly: writes happen only when the user flips a setting.
 *
 * The values are Compose state, so a screen that formats with them redraws when they change.
 */
object DisplayFormat {
    private const val SQUARE_METRES_PER_SQUARE_FOOT = 0.09290304
    private const val SQUARE_METRES_PER_SQUARE_MILE = 2_589_988.110336

    var useImperialSpeed: Boolean by mutableStateOf(false)
    var use24HourTime: Boolean by mutableStateOf(true)
    var useImperialElevation: Boolean by mutableStateOf(false)
    var useImperialDistance: Boolean by mutableStateOf(false)

    @android.annotation.SuppressLint("StaticFieldLeak") // application context only; outlives everything
    @Volatile private var appContext: Context? = null

    /** Seed the holder from the Application: stores the app context that backs the localized
     *  fragments below, and the device clock setting as the 24-hour default. */
    fun init(context: Context) {
        appContext = context.applicationContext
        use24HourTime = DateFormat.is24HourFormat(context)
    }

    /** Localized string via the app locale, or null before [init] (e.g. JVM unit tests),
     *  in which case callers fall back to their English literal. */
    internal fun appString(resId: Int, vararg formatArgs: Any): String? =
        (AppLocale.context() ?: appContext)?.getString(resId, *formatArgs)

    /** The locale date and number formats resolve in: the app's chosen language, which on
     *  Android 8-12 differs from [Locale.getDefault] (the system language). */
    fun locale(): Locale = AppLocale.locale()

    /** Clock-time pattern honouring the user's 12/24-hour choice. */
    fun timePattern(withSeconds: Boolean = false): String = when {
        use24HourTime && withSeconds -> "HH:mm:ss"
        use24HourTime -> "HH:mm"
        withSeconds -> "h:mm:ss a"
        else -> "h:mm a"
    }

    fun timeFormat(withSeconds: Boolean = false): SimpleDateFormat =
        SimpleDateFormat(timePattern(withSeconds), locale())

    /** Wall-clock time of a message or conversation timestamp, in the user's clock format.
     *  Shared by the chat bubbles and the conversation/circle rows, which each used to carry a
     *  private copy of this one-liner. */
    fun timeOfDay(millis: Long): String = timeFormat().format(java.util.Date(millis))

    /**
     * A conversation row's last-message stamp: the time for a message from today, otherwise the
     * date (with the year only when it differs), so a week-old chat doesn't read like today's.
     */
    fun conversationTimestamp(millis: Long): String {
        val cal = java.util.Calendar.getInstance().also { it.timeInMillis = millis }
        val today = java.util.Calendar.getInstance()
        val sameYear = cal.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
        return when {
            sameYear && cal.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR) ->
                timeOfDay(millis)
            sameYear -> SimpleDateFormat("d MMM", locale()).format(java.util.Date(millis))
            else -> SimpleDateFormat("d MMM yyyy", locale()).format(java.util.Date(millis))
        }
    }

    /** When something happened, for a line that must stay true later: the time, after the date when it
     *  wasn't today. */
    fun dateAndTime(millis: Long, now: Long = System.currentTimeMillis()): String =
        if (isDifferentDay(millis, now)) "${conversationTimestamp(millis)} ${timeOfDay(millis)}" else timeOfDay(millis)

    /** True when two times fall on different calendar days in the device's time zone. */
    fun isDifferentDay(first: Long, second: Long): Boolean {
        val zone = java.time.ZoneId.systemDefault()
        fun day(millis: Long) = java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        return day(first) != day(second)
    }

    /** Heading for a day of messages: "Today", "Yesterday", or the date (with the year only when
     *  it isn't this one), in the app's language. */
    fun dayHeading(millis: Long, now: Long = System.currentTimeMillis()): String {
        val zone = java.time.ZoneId.systemDefault()
        val day = java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val direction = when (day) {
            today -> RelativeDateTimeFormatter.Direction.THIS
            today.minusDays(1) -> RelativeDateTimeFormatter.Direction.LAST
            else -> null
        }
        if (direction != null) {
            return RelativeDateTimeFormatter.getInstance(ULocale.forLocale(locale()))
                .format(direction, RelativeDateTimeFormatter.AbsoluteUnit.DAY)
                .replaceFirstChar { it.titlecase(locale()) }
        }
        val skeleton = if (day.year == today.year) "EEEdMMM" else "dMMMyyyy"
        val pattern = DateFormat.getBestDateTimePattern(locale(), skeleton)
        return SimpleDateFormat(pattern, locale()).format(java.util.Date(millis))
    }

    /**
     * Speed value converted from metres/second to the user's unit, e.g. "12 km/h" or "8 mph".
     * Rounded, not truncated, like the other value helpers: truncation read a step low
     * (12.9 km/h showed as "12 km/h") and a slow walk as "0 km/h".
     */
    fun speedValue(speedMps: Float): String {
        val converted = if (useImperialSpeed) speedMps * 2.236936f else speedMps * 3.6f
        val unit = if (useImperialSpeed) "mph" else "km/h"
        return "${Math.round(converted)} $unit"
    }

    /** Elevation value converted from metres to the user's unit, e.g. "412 m" or "1352 ft". */
    fun elevationValue(altitudeMeters: Double): String {
        val converted = if (useImperialElevation) altitudeMeters * 3.28084 else altitudeMeters
        val unit = if (useImperialElevation) "ft" else "m"
        return "${Math.round(converted)} $unit"
    }

    /**
     * Area in the user's unit: "850 m²"/"9,150 ft²" for small areas and
     * "1.2 km²"/"0.5 mi²" once large. Used for polygon fences, where a radius would be
     * meaningless.
     */
    fun areaValue(squareMetres: Double): String {
        val safe = squareMetres.coerceAtLeast(0.0)
        return if (useImperialDistance) {
            if (safe < SQUARE_METRES_PER_SQUARE_MILE) {
                "${Math.round(safe / SQUARE_METRES_PER_SQUARE_FOOT)} ft²"
            } else {
                "${"%.1f".format(locale(), safe / SQUARE_METRES_PER_SQUARE_MILE)} mi²"
            }
        } else {
            if (safe < 1_000_000) "${Math.round(safe)} m²"
            else "${"%.1f".format(locale(), safe / 1_000_000.0)} km²"
        }
    }

    /**
     * Linear distance (accuracy, geofence/proximity radius, thinning threshold) converted from
     * metres to the user's unit. Small values stay in feet/metres for precision and roll up to
     * miles/kilometres once large: e.g. "42 m"/"138 ft", "1.2 km"/"1.2 mi".
     */
    fun distanceValue(meters: Double): String {
        if (useImperialDistance) {
            val feet = meters * 3.28084
            return if (feet < 5280) "${Math.round(feet)} ft"
                   else "${"%.1f".format(locale(), feet / 5280.0)} mi"
        }
        return if (meters < 1000) "${Math.round(meters)} m"
               else "${"%.1f".format(locale(), meters / 1000.0)} km"
    }

    /**
     * Relative "last seen" label: "Just now" / "5m ago" within the hour, a clock time within
     * the last 24 hours, "d MMM, <time>" for older same-year timestamps, and "d MMM yyyy"
     * once the year differs. Shared by the map, chat and contacts screens, which pass the
     * [nowMs] of a ticking clock (see [com.locapeer.ui.components.rememberRelativeTimeClock]) so
     * the label keeps up while the screen stays open.
     */
    fun relativeTimestamp(millis: Long, nowMs: Long = System.currentTimeMillis()): String {
        val diffMs = nowMs - millis
        return when {
            diffMs < 60_000 ->
                appString(com.locapeer.R.string.time_just_now) ?: "Just now"
            diffMs < 3_600_000 ->
                appString(com.locapeer.R.string.time_minutes_ago, diffMs / 60_000) ?: "${diffMs / 60_000}m ago"
            diffMs < 86_400_000 -> timeFormat().format(java.util.Date(millis))
            else -> {
                val cal = java.util.Calendar.getInstance().also { it.timeInMillis = millis }
                val today = java.util.Calendar.getInstance().also { it.timeInMillis = nowMs }
                val fmt = if (cal.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR))
                    SimpleDateFormat("d MMM, ${timePattern()}", locale())
                else
                    SimpleDateFormat("d MMM yyyy", locale())
                fmt.format(java.util.Date(millis))
            }
        }
    }

    /** Direction string from a 0-360 degree bearing, e.g. "N", "SW". */
    fun bearingToCardinal(bearing: Float): String {
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val normalized = ((bearing % 360f) + 360f) % 360f
        return dirs[((normalized + 22.5f) / 45f).toInt() % 8]
    }

    /** "47m" / "2h 5m" / "1d 3h" type human-readable duration from seconds remaining. */
    fun humanizeRemaining(secsLeft: Long): String {
        if (secsLeft <= 0) return "-"
        // Round up: 30 s left read as "0m", which looked like the window had already ended.
        val totalMin = 1 + (secsLeft - 1) / 60
        val days = totalMin / (24 * 60)
        val hours = (totalMin % (24 * 60)) / 60
        val mins = totalMin % 60
        return buildString {
            if (days > 0) append("${days}d ")
            // Don't render a zero hour slot ("1d 0h 5m" reads as an error); a day-long
            // remaining window shows "1d 5m" directly.
            if (hours > 0) append("${hours}h ")
            append("${mins}m")
        }.trim()
    }

    /**
     * A minute-of-day value (e.g. from the quiet-hours pickers) as a clock string honouring
     * the user's 12/24-hour choice: 1320 -> "22:00" or "10:00 PM". Formatted in UTC, which has
     * every minute of the day: in the local zone a time skipped by today's clock change (02:30)
     * would read an hour late.
     */
    fun clockMinute(minuteOfDay: Int): String {
        val minute = (minuteOfDay % (24 * 60)).coerceAtLeast(0)
        val format = timeFormat().apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        return format.format(java.util.Date(minute * 60_000L))
    }
}

package com.locapeer.sharing

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val scheduleJson = Json { ignoreUnknownKeys = true }

/** Longest label a stored rule may carry, matching the cap the app puts on other names. */
private const val MAX_RULE_LABEL_CHARS = 100

/** Most rules one schedule may hold. A handful of windows covers a week; more is not a schedule. */
private const val MAX_RULES_PER_SCHEDULE = 16

/** Largest minute of a day, 23:59. */
private const val MAX_MINUTE_OF_DAY = 1_439

/** The seven weekday bits the matcher reads. */
private const val DAYS_MASK = 0b1111111

@Serializable
data class ScheduleRule(
    val id: String,
    val label: String = "",
    val days: Int = 0b1111111,
    val startMinute: Int = 0,
    val endMinute: Int = 1439
)

fun newScheduleRule() = ScheduleRule(id = java.util.UUID.randomUUID().toString())

/**
 * Reads a stored rule list with every field brought into the range the engine and the editors
 * work with. Stored JSON can come from a restored backup or an older build: an out-of-range
 * minute would silently become a wrap-around window on the wrong day (see
 * [SharingSchedule.isActive]), and a long list would make the week scan in
 * [SharingSchedule.quietUntilMs] do needless work.
 */
fun String.toScheduleRules(): List<ScheduleRule> =
    try {
        scheduleJson.decodeFromString<List<ScheduleRule>>(this)
            .take(MAX_RULES_PER_SCHEDULE)
            .map { rule ->
                rule.copy(
                    label = rule.label.trim().take(MAX_RULE_LABEL_CHARS),
                    days = rule.days and DAYS_MASK,
                    startMinute = rule.startMinute.coerceIn(0, MAX_MINUTE_OF_DAY),
                    endMinute = rule.endMinute.coerceIn(0, MAX_MINUTE_OF_DAY)
                )
            }
    } catch (_: Exception) {
        emptyList()
    }

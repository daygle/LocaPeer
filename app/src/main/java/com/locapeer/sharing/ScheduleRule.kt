package com.locapeer.sharing

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val scheduleJson = Json { ignoreUnknownKeys = true }

/** Longest label a stored rule may carry, matching the cap the app puts on other names. */
private const val MAX_RULE_LABEL_CHARS = 100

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

fun String.toScheduleRules(): List<ScheduleRule> = parseScheduleRules().orEmpty()

/** An empty list permits sharing at all times. A corrupt schedule must instead
 *  remain closed and editable, without changing the fallback for local alerts. */
internal fun String.toSharingRules(): List<ScheduleRule> =
    parseScheduleRules() ?: listOf(ScheduleRule(id = "invalid-schedule", days = 0))

/**
 * Reads a stored rule list with every field brought into the range the engine and the editors
 * work with. Stored JSON can come from a restored backup or an older build: an out-of-range
 * minute would silently become a wrap-around window on the wrong day (see
 * [SharingSchedule.isActive]).
 *
 * Every rule is kept, however many there are: the editor saves what the user sees, so dropping
 * one on read would leave a rule on screen that never runs.
 */
private fun String.parseScheduleRules(): List<ScheduleRule>? =
    try {
        val decoded = scheduleJson.decodeFromString<List<ScheduleRule>>(this)
        val seenIds = HashSet<String>()
        val reserved = decoded.mapTo(HashSet()) { it.id.trim() }
        decoded.mapIndexed { index, rule ->
            // The editor keys its list by id, so a blank or repeated id (a hand-edited or
            // older backup) would crash it with "Key was already used". Keep repairs stable across repeated reads.
            val storedId = rule.id.trim()
            val id = if (storedId.isNotEmpty() && seenIds.add(storedId)) {
                storedId
            } else {
                var suffix = 0
                var candidate: String
                do {
                    candidate = java.util.UUID.nameUUIDFromBytes(
                        "schedule-$index-${suffix++}".toByteArray()
                    ).toString()
                } while (candidate in reserved || !seenIds.add(candidate))
                candidate
            }
            rule.copy(
                id = id,
                label = rule.label.trim().take(MAX_RULE_LABEL_CHARS),
                days = rule.days and DAYS_MASK,
                startMinute = rule.startMinute.coerceIn(0, MAX_MINUTE_OF_DAY),
                endMinute = rule.endMinute.coerceIn(0, MAX_MINUTE_OF_DAY)
            )
        }
    } catch (_: Exception) {
        null
    }

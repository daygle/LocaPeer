package com.locapeer.settings

import kotlinx.coroutines.flow.first

/** A circle the user explicitly left: its owner at that moment, and when we left (epoch seconds). */
data class LeftCircle(
    val circleId: String,
    val creatorPubkey: String,
    val leftAt: Long,
    val controlVersion: Long? = null
)

/**
 * Upper bound on stored leave records. The record's only job is to stop a straggling
 * message re-creating a circle the user left; that matters for recent leaves, not for
 * hundreds of them, and the encoded list is read on every settings emission. 200 is far
 * more than a person accumulates and still bounds the string to a few tens of kilobytes.
 */
internal const val MAX_LEFT_CIRCLE_RECORDS = 200

/**
 * Decode the stored leave records: comma-separated `id:creator:leftAt` entries. A bare id written
 * by an older version decodes with no known owner and time 0.
 */
internal fun decodeLeftCircles(raw: String?): Map<String, LeftCircle> {
    if (raw.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, LeftCircle>()
    for (entry in raw.split(',')) {
        if (result.size >= MAX_LEFT_CIRCLE_RECORDS) break
        if (entry.isBlank()) continue
        val parts = entry.split(':')
        val leftAt = parts.getOrNull(2)?.toLongOrNull()
        if (parts.size in 3..4 && leftAt != null && parts[0].isNotBlank()) {
            result[parts[0]] = LeftCircle(parts[0], parts[1], leftAt, parts.getOrNull(3)?.toLongOrNull())
        } else {
            result[entry] = LeftCircle(entry, "", 0L)
        }
    }
    return result
}

/** Oldest leaves fall off first; a duplicate id keeps its most recent leave. */
internal fun encodeLeftCircles(circles: Collection<LeftCircle>): String =
    circles.asSequence()
        .sortedByDescending { it.leftAt }
        .distinctBy { it.circleId }
        .take(MAX_LEFT_CIRCLE_RECORDS)
        .joinToString(",") {
            val record = "${it.circleId}:${it.creatorPubkey}:${it.leftAt}"
            if (it.controlVersion == null) record else "$record:${it.controlVersion}"
        }

package com.locapeer.messaging

import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.util.DisplayFormat

internal const val SEARCH_DEBOUNCE_MS = 200L
internal const val MAX_SEARCH_HITS = 200
private const val SNIPPET_LEAD_CHARS = 30

/** One message found by the search, with the conversation it belongs to. */
data class MessageHit(
    val message: MessageEntity,
    val conversationName: String,
    val isCircle: Boolean,
    val isArchived: Boolean,
)

/** LIKE patterns for [query] as typed, in lower case, in upper case and capitalized. */
internal fun searchPatterns(query: String): List<String> {
    val locale = DisplayFormat.locale()
    val lower = query.lowercase(locale)
    return listOf(query, lower, query.uppercase(locale), lower.replaceFirstChar { it.titlecase(locale) })
        .map { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
}

/** Names each found message's conversation. One with a contact whose messages are blocked, or
 *  whose conversation is gone, is left out. */
internal fun messageHitsOf(
    found: List<MessageEntity>,
    peers: List<PeerEntity>,
    circles: List<CircleEntity>,
): List<MessageHit> {
    val peerById = peers.associateBy { it.deviceId }
    val circleById = circles.associateBy { it.id }
    return found.mapNotNull { msg ->
        if (msg.groupId != null) {
            circleById[msg.groupId]?.let { MessageHit(msg, it.name, isCircle = true, isArchived = it.isArchived) }
        } else {
            peerById[msg.peerId]?.takeIf { it.messagingEnabled }
                ?.let { MessageHit(msg, it.displayName, isCircle = false, isArchived = it.isArchived) }
        }
    }
}

/** The part of [text] to show for a hit, starting shortly before the first match. */
internal fun snippetAround(text: String, query: String): String {
    val flat = text.replace('\n', ' ')
    val at = flat.indexOf(query, ignoreCase = true)
    if (at <= SNIPPET_LEAD_CHARS) return flat
    var from = at - SNIPPET_LEAD_CHARS
    if (flat[from].isLowSurrogate()) from++
    return "…" + flat.substring(from)
}

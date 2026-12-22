package com.locapeer.messaging

import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity

internal const val SEARCH_DEBOUNCE_MS = 200L
internal const val MAX_SEARCH_HITS = 200
internal const val SEARCH_PAGE_SIZE = 500
private const val SNIPPET_LEAD_CHARS = 30

/** One message found by the search, with the conversation it belongs to. */
data class MessageHit(
    val message: MessageEntity,
    val conversationName: String,
    val isCircle: Boolean,
    val isArchived: Boolean,
)

/** The list a hit belongs to; each is limited on its own, so one can't crowd out another. */
internal enum class HitSection { CHATS, CIRCLES, ARCHIVED }

internal val MessageHit.section: HitSection
    get() = when {
        isArchived -> HitSection.ARCHIVED
        isCircle -> HitSection.CIRCLES
        else -> HitSection.CHATS
    }

/**
 * The newest [MAX_SEARCH_HITS] messages of each section whose text or file name contains [query],
 * whatever the case. A message whose conversation is gone, or with a contact whose messages are
 * blocked, is left out. [olderThan] returns the page of messages after the given one.
 */
internal suspend fun findMessages(
    query: String,
    peers: List<PeerEntity>,
    circles: List<CircleEntity>,
    olderThan: suspend (time: Long, id: String, limit: Int) -> List<MessageEntity>,
): List<MessageHit> {
    val peerById = peers.filter { it.messagingEnabled }.associateBy { it.deviceId }
    val circleById = circles.associateBy { it.id }
    fun hitOf(msg: MessageEntity): MessageHit? {
        if (!msg.content.contains(query, ignoreCase = true) &&
            msg.mediaFilename?.contains(query, ignoreCase = true) != true
        ) return null
        return if (msg.groupId != null) {
            circleById[msg.groupId]?.let { MessageHit(msg, it.name, isCircle = true, isArchived = it.isArchived) }
        } else {
            peerById[msg.peerId]?.let { MessageHit(msg, it.displayName, isCircle = false, isArchived = it.isArchived) }
        }
    }
    val hits = HitSection.entries.associateWith { mutableListOf<MessageHit>() }
    var time = Long.MAX_VALUE
    var id = ""
    do {
        val page = olderThan(time, id, SEARCH_PAGE_SIZE)
        page.forEach { msg ->
            val hit = hitOf(msg) ?: return@forEach
            val list = hits.getValue(hit.section)
            if (list.size < MAX_SEARCH_HITS) list += hit
        }
        page.lastOrNull()?.let { time = it.timestamp; id = it.id }
    } while (page.size == SEARCH_PAGE_SIZE && hits.values.any { it.size < MAX_SEARCH_HITS })
    return hits.values.flatten()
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

package com.locapeer.messaging

import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity

internal const val SEARCH_DEBOUNCE_MS = 200L
internal const val MAX_SEARCH_HITS = 200
internal const val SEARCH_PAGE_SIZE = 500
private const val SNIPPET_LEAD_CHARS = 30

/** Query characters used in a [searchPattern]: enough to narrow it down, within SQLite's limit. */
private const val MAX_PATTERN_CHARS = 100

/** Letters that a letter outside A-Z equals when case is ignored: dotted and dotless i, the
 *  Kelvin sign and the long s. SQLite doesn't know about those. */
private const val LETTERS_WITH_OTHER_FORMS = "iksIKS"

/**
 * An SQL LIKE pattern, with \ as its escape, that fits every text containing [query] whatever the
 * case. SQLite ignores case for A-Z only, so every other character that may differ stands for any
 * character, and some texts that don't contain [query] fit too.
 */
internal fun searchPattern(query: String): String = buildString {
    append('%')
    var at = 0
    var count = 0
    while (at < query.length && count++ < MAX_PATTERN_CHARS) {
        val char = query.codePointAt(at)
        at += Character.charCount(char)
        when {
            char > 0x7F || char.toChar() in LETTERS_WITH_OTHER_FORMS -> append('_')
            char.toChar() in "%_\\" -> append('\\').append(char.toChar())
            else -> append(char.toChar())
        }
    }
    append('%')
}

/** One message found by the search, with the conversation it belongs to. */
data class MessageHit(
    val message: MessageEntity,
    val conversationName: String,
    val isCircle: Boolean,
    val isArchived: Boolean,
)

/** The list a hit belongs to; each is limited on its own, so one can't crowd out another. */
internal enum class HitSection { CHATS, CIRCLES, ARCHIVED }

internal val MessageHit.section: HitSection get() = hitSection(isCircle, isArchived)

private fun hitSection(isCircle: Boolean, isArchived: Boolean) = when {
    isArchived -> HitSection.ARCHIVED
    isCircle -> HitSection.CIRCLES
    else -> HitSection.CHATS
}

/**
 * The newest [MAX_SEARCH_HITS] messages of each section whose text or file name contains [query],
 * whatever the case. A message whose conversation is gone, or with a contact whose messages are
 * blocked, is left out. [matchingOlderThan] returns the page of messages after the given one that fit
 * a [searchPattern].
 */
internal suspend fun findMessages(
    query: String,
    peers: List<PeerEntity>,
    circles: List<CircleEntity>,
    matchingOlderThan: suspend (pattern: String, time: Long, id: String, limit: Int) -> List<MessageEntity>,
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
    // A section without conversations never fills up, so it must not keep the search going.
    val searched = peerById.values.map { hitSection(isCircle = false, it.isArchived) }.toSet() +
        circles.map { hitSection(isCircle = true, it.isArchived) }
    val hits = HitSection.entries.associateWith { mutableListOf<MessageHit>() }
    var time = Long.MAX_VALUE
    var id = ""
    val pattern = searchPattern(query)
    do {
        val page = matchingOlderThan(pattern, time, id, SEARCH_PAGE_SIZE)
        page.forEach { msg ->
            val hit = hitOf(msg) ?: return@forEach
            val list = hits.getValue(hit.section)
            if (list.size < MAX_SEARCH_HITS) list += hit
        }
        page.lastOrNull()?.let { time = it.timestamp; id = it.id }
    } while (page.size == SEARCH_PAGE_SIZE && searched.any { hits.getValue(it).size < MAX_SEARCH_HITS })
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

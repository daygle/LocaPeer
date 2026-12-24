package com.locapeer.subscriber

import com.locapeer.nostr.NostrEvent

private const val MAX_EARLY_EVENTS = 500
// Edits carry the whole new text, so the count alone doesn't bound the memory held.
private const val MAX_EARLY_CHARS = 2 * 1024 * 1024
private const val MAX_REACTION_TIMES = 500

/**
 * Puts edits and reactions right that arrive in the wrong order. Relays send stored events newest
 * first, so after an offline stretch an edit or reaction normally comes before its message, and a
 * changed reaction before the one it replaced. In memory only, and touched only from the ordered
 * event collector.
 */
internal class EarlyMessageEvents(
    private val maxEvents: Int = MAX_EARLY_EVENTS,
    private val maxChars: Int = MAX_EARLY_CHARS,
) {
    private data class Key(val kind: Int, val signer: String, val groupId: String?, val targetId: String)
    private class Held(val event: NostrEvent, val orderMs: Long)

    private val held = LinkedHashMap<Key, Held>()
    private var heldChars = 0

    /** "reactor:message row id" to the time of the newest reaction applied, oldest use first. */
    private val reactionTimes = LinkedHashMap<String, Long>()

    /**
     * Keeps [event] until the message it targets is stored. Of several from one signer about one
     * message only the newest by [orderMs] counts. Past the bounds the oldest arrivals are dropped.
     */
    fun hold(event: NostrEvent, groupId: String?, targetId: String, orderMs: Long) {
        val key = Key(event.kind, event.pubkey, groupId, targetId)
        val known = held[key]
        if (known != null) {
            if (known.orderMs > orderMs) return
            forget(key)
        }
        held[key] = Held(event, orderMs)
        heldChars += event.content.length
        while (held.size > maxEvents || heldChars > maxChars) forget(held.keys.first())
    }

    /** Hands out the events waiting for the message [targetId], which is stored now. */
    fun take(groupId: String?, targetId: String): List<NostrEvent> {
        val keys = held.keys.filter { it.targetId == targetId && it.groupId == groupId }
        return keys.mapNotNull { forget(it)?.event }
    }

    private fun forget(key: Key): Held? = held.remove(key)?.also { heldChars -= it.event.content.length }

    /** False when a newer reaction of [reactor] to the row [messageId] was applied already. */
    fun isNewestReaction(reactor: String, messageId: String, createdAt: Long): Boolean {
        val key = "$reactor:$messageId"
        val last = reactionTimes.remove(key)
        reactionTimes[key] = maxOf(last ?: createdAt, createdAt)
        if (reactionTimes.size > MAX_REACTION_TIMES) {
            val _ = reactionTimes.remove(reactionTimes.keys.first())
        }
        return last == null || createdAt >= last
    }
}

package com.locapeer.messaging

import kotlinx.serialization.Serializable

@Serializable
data class ReadReceiptPayload(val eventIds: List<String>) {
    companion object {
        /** Ids per receipt this app sends; larger backlogs go out as several receipts. */
        const val SEND_CHUNK = 200
        /** Ids a received receipt may carry. Above [SEND_CHUNK] so receipts from older app
         *  versions (which sent a whole backlog in one) still apply, but bounded so one receipt
         *  can't force an unbounded number of database updates. */
        const val MAX_IDS = 1000
    }
}

@Serializable
data class DeliveryAckPayload(val eventId: String)

/**
 * Emoji reaction to an existing message, delivered as an encrypted [NostrEventKind.MESSAGE_REACTION]
 * event.
 *
 * [targetId] identifies the target on the recipient's side: for a 1:1 message it is the target's
 * Nostr event id, and for a circle message it is the author's logical message id (carried as
 * [com.locapeer.messaging.GroupMessage.mid]). An empty [emoji] clears the reaction.
 */
@Serializable
data class ReactionPayload(
    val targetId: String,
    val emoji: String,
    /** Circle id when the target belongs to a circle thread; null for a 1:1 message. */
    val groupId: String? = null,
    /** When the reactor chose this reaction, in epoch ms. The event's own time is whole
     *  seconds, so this orders reactions made within one second; 0 (absent) falls back to the
     *  event time, as sent by older releases. */
    val reactedAt: Long = 0L
) {
    companion object {
        /** A reaction is one emoji (plus optional modifiers); cap it so a hostile payload can't
         *  bloat a row or the bubble layout. */
        const val MAX_EMOJI_CHARS = 16
    }
}

/**
 * The time a reaction is ordered by, in epoch ms. [payloadReactedAt] is trusted only when it is
 * within a second of the signed [eventCreatedAtSec]; otherwise the event time alone is used, so
 * a sender cannot choose an ordering value that blocks every later reaction.
 */
internal fun reactionOrderingTime(eventCreatedAtSec: Long, payloadReactedAt: Long): Long {
    val signedMs = eventCreatedAtSec.coerceIn(0L, Long.MAX_VALUE / 1000L) * 1000L
    val earliest = maxOf(0L, signedMs - 1000L)
    val latest = minOf(Long.MAX_VALUE, signedMs + 999L)
    return if (payloadReactedAt in earliest..latest) payloadReactedAt else signedMs
}

/**
 * The author's edit of a text message, delivered as an encrypted [NostrEventKind.MESSAGE_EDIT]
 * event. [targetId] addresses the message the same way [ReactionPayload.targetId] does: the Nostr
 * event id for a 1:1 message, the author's logical message id for a circle message.
 */
@Serializable
data class MessageEditPayload(
    val targetId: String,
    val text: String,
    /** Circle id when the target belongs to a circle thread; null for a 1:1 message. */
    val groupId: String? = null,
    /** When the author made the edit, in epoch ms. The event's own time is whole seconds, so
     *  this orders edits made within one second; 0 (absent) falls back to the event time. */
    val editedAt: Long = 0L
)

/**
 * Links a 1:1 reply to the message it quotes, delivered as an encrypted
 * [NostrEventKind.MESSAGE_REPLY] event after the reply itself. Both ids are Nostr event ids,
 * which both sides of a 1:1 conversation share.
 */
@Serializable
data class MessageReplyPayload(
    /** Event id of the reply. */
    val messageId: String,
    /** Event id of the quoted message. */
    val targetId: String
)

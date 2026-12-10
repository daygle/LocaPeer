package com.locapeer.data.entity

import androidx.room.Entity

/**
 * One emoji reaction from one participant on one circle message.
 *
 * Circle chats keep a row per (message, reactor) so several members can react independently and
 * every bubble can show who reacted. 1:1 chats keep using the single `reaction` / `peerReaction`
 * columns on [MessageEntity], where there is only ever one person on each side.
 */
@Entity(
    tableName = "message_reactions",
    // The primary key (messageId, reactorPubkey) already serves lookups by messageId.
    primaryKeys = ["messageId", "reactorPubkey"],
)
data class MessageReactionEntity(
    val messageId: String,
    val reactorPubkey: String,
    val emoji: String,
    val updatedAt: Long
)

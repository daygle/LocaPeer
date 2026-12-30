package com.locapeer.data.entity

import androidx.room.Entity

/**
 * The newest sender ordering value seen for one reactor's reaction on one local message row.
 *
 * The visible emoji lives in `messages.peerReaction` (1:1) or `message_reactions` (circles).
 * Keeping the order separately means clearing a reaction leaves its order behind, so an older
 * reaction delivered later cannot bring it back, including after a restart.
 */
@Entity(
    tableName = "reaction_orders",
    primaryKeys = ["messageId", "reactorPubkey"],
)
data class ReactionOrderEntity(
    val messageId: String,
    val reactorPubkey: String,
    val orderedAt: Long,
)

package com.locapeer.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * How far one member's copy of a circle message got. Each member is sent an event of their own, so
 * relay answers, delivery acks and read receipts name [eventId]. The message's own deliveryState
 * is the least advanced of these; the chat shows [overallState] of those that still count.
 */
@Entity(tableName = "circle_receipts", indices = [Index("messageId")])
data class CircleReceiptEntity(
    @PrimaryKey val eventId: String,
    val messageId: String,
    val memberPubkey: String,
    /** A [DeliveryState] name. */
    val state: String = DeliveryState.SENDING.name,
    /** When this copy was queued. A retry can be much later than the message's own time. */
    val queuedAt: Long = System.currentTimeMillis(),
)

/** The state of the least advanced of these copies, a failed one first, or null without any. */
internal fun List<CircleReceiptEntity>.overallState(): String? =
    // An unknown state counts as READ, as in CircleReceiptDao.updateMessage.
    minOfOrNull { receipt ->
        STATES_BY_PROGRESS.indexOf(receipt.state).takeIf { it >= 0 } ?: STATES_BY_PROGRESS.lastIndex
    }?.let(STATES_BY_PROGRESS::get)

private val STATES_BY_PROGRESS =
    listOf(DeliveryState.FAILED, DeliveryState.SENDING, DeliveryState.SENT, DeliveryState.DELIVERED, DeliveryState.READ)
        .map { it.name }

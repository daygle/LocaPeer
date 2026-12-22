package com.locapeer.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * How far one member's copy of a circle message got. Each member is sent an event of their own, so
 * relay answers, delivery acks and read receipts name [eventId]. The message's own deliveryState
 * is the least advanced of these.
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

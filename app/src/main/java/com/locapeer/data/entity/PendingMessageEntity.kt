package com.locapeer.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Every flush and backlog trim filters by relayUrl.
@Entity(tableName = "pending_messages", indices = [Index("relayUrl")])
data class PendingMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val relayUrl: String,
    val content: String, // The full Nostr JSON message
    val createdAt: Long = System.currentTimeMillis()
)

/** A queued message as the queue screen lists it: [head] is only the start of its content. */
data class QueuedMessage(
    val id: Long,
    val relayUrl: String,
    val createdAt: Long,
    val head: String
)

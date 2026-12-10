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

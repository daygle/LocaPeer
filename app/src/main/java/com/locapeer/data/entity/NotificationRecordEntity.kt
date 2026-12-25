package com.locapeer.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** One notification that was shown, for the Notification History screen. */
@Entity(tableName = "notification_history", indices = [Index("shownAt"), Index("contactId")])
data class NotificationRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The time the notification carried. */
    val shownAt: Long,
    val title: String,
    val text: String,
    /** The contact it was about (their public key), so it goes when they do. */
    val contactId: String?
)

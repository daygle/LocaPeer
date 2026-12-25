package com.locapeer.notifications

import android.app.Notification
import android.app.NotificationManager
import com.locapeer.data.dao.NotificationRecordDao
import com.locapeer.data.entity.NotificationRecordEntity
import com.locapeer.util.backgroundScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val DAY_MS = 86_400_000L
private const val HISTORY_DAYS = 30
private const val MAX_RECORDS = 1_000

/**
 * Shows notifications and remembers them for the Notification History screen. Every alert goes
 * through [post]. Message notifications don't: their text stays in the chats, where deleting a
 * message removes it.
 */
@Singleton
class NotificationHistory @Inject constructor(
    private val notificationManager: NotificationManager,
    private val dao: NotificationRecordDao
) {
    private val scope = backgroundScope("NotificationHistory")

    /**
     * [contactId] is the public key of the contact it is about. [text] replaces the notification's
     * own text in the history. [remember] is false for one that only refreshes what is shown.
     */
    fun post(
        tag: String?,
        id: Int,
        notification: Notification,
        contactId: String? = null,
        text: String? = null,
        remember: Boolean = true
    ) {
        // First, and whatever happens to the record: an alert must never wait for the database.
        notificationManager.notify(tag, id, notification)
        if (!remember) return
        val extras = notification.extras
        val record = NotificationRecordEntity(
            shownAt = notification.`when`,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            text = text ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            contactId = contactId
        )
        scope.launch { dao.add(record, MAX_RECORDS) }
    }

    companion object {
        /**
         * Records older than this are deleted: after 30 days, or sooner if the user keeps location
         * history for less, since the alerts say where contacts were. [locationDays] 0 = kept forever.
         */
        fun cutoff(nowMs: Long, locationDays: Int): Long =
            nowMs - (if (locationDays > 0) minOf(locationDays, HISTORY_DAYS) else HISTORY_DAYS) * DAY_MS
    }
}

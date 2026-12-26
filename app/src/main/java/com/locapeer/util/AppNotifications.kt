package com.locapeer.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import com.locapeer.R

/**
 * Shared notification plumbing: the channel ids every poster uses, channel creation, and the
 * clean-up that keeps the tray in step with what the app shows (a conversation that was read,
 * or a contact or circle that no longer exists).
 */
object AppNotifications {
    const val CHANNEL_ALERTS = "locapeer_alerts"
    const val CHANNEL_MESSAGES = "locapeer_messages"

    /** Notification id of every message notification; the conversation id is the tag. */
    const val ID_MESSAGE = 10000
    const val ID_REACTION = 10050

    /**
     * The conversation (contact device id or circle id) whose chat is on screen right now, or
     * null. A message arriving there is already visible and marked read, so it gets no
     * notification. Set and cleared by the chat screens from their own lifecycle.
     */
    @Volatile var visibleConversation: String? = null

    /**
     * Creates (or re-labels, after a language change) the alert and message channels. Cheap and
     * idempotent, and called synchronously at app start: a channel that doesn't exist yet makes
     * Android drop the notification, so a worker that runs before the app's background start-up
     * finishes must still find them.
     */
    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                context.getString(R.string.channel_name_alerts),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.channel_desc_alerts)
                // Redact contact names / coordinates on the device lock screen by default.
                // Takes effect on new installs (Android ignores channel-property changes after
                // creation); the per-notification setVisibility on the sensitive alerts covers
                // existing installs too.
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_MESSAGES,
                context.getString(R.string.channel_name_messages),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.channel_desc_messages)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            }
        )
    }

    /** Tag of the notification about one person's reaction to one message. */
    fun reactionTag(conversationId: String, messageId: String, reactor: String): String =
        "$conversationId|$messageId|$reactor"

    /** Clears the message and reaction notifications of [conversationId] (contact device id or circle id). */
    fun cancelConversation(context: Context, conversationId: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(conversationId, ID_MESSAGE)
        cancelReactions(nm, reactionTag(conversationId, messageId = "", reactor = "").removeSuffix("|"))
    }

    /** Clears the message and reaction notifications of every conversation. */
    fun cancelAllConversations(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.activeNotifications
                .filter { it.id == ID_MESSAGE || it.id == ID_REACTION }
                .forEach { nm.cancel(it.tag, it.id) }
        } catch (e: Exception) {
            Log.w("AppNotifications", "Failed to clear message notifications", e)
        }
    }

    /** Clears the notifications about reactions to one message. */
    fun cancelReactionsTo(context: Context, conversationId: String, messageId: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        cancelReactions(nm, reactionTag(conversationId, messageId, reactor = ""))
    }

    private fun cancelReactions(nm: NotificationManager, tagPrefix: String) {
        try {
            nm.activeNotifications
                .filter { it.id == ID_REACTION && it.tag?.startsWith(tagPrefix) == true }
                .forEach { nm.cancel(it.tag, it.id) }
        } catch (e: Exception) {
            Log.w("AppNotifications", "Failed to clear reaction notifications", e)
        }
    }

    /** Whether [conversationId]'s message notification is showing. */
    fun isShown(context: Context, conversationId: String): Boolean =
        conversationId in shownConversations(context)

    /** The chats and circles whose message notification is in the tray. */
    fun shownConversations(context: Context): List<String> = try {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.filter { it.id == ID_MESSAGE }?.mapNotNull { it.tag }.orEmpty()
    } catch (e: Exception) {
        Log.w("AppNotifications", "Failed to read the shown notifications", e)
        emptyList()
    }

    /**
     * Clears every notification about a contact once that contact is gone. Left in the tray
     * they would open a contact that no longer exists.
     *
     * Most posters tag with the contact's device id - messages, proximity and missed-heartbeat
     * alerts with the id itself, geofence alerts with "<fence id>:<device id>". The alerts that
     * arrive on the wire (SOS, live watch, tracking alert, track request, supervised register)
     * are tagged with the *signer's public key* instead, because a payload's self-declared
     * device id can be forged (see the SOS poster). [publicKeyHex] covers those; without it a
     * removal left the contact's SOS and watch alerts behind.
     */
    fun cancelForContact(context: Context, deviceId: String, publicKeyHex: String? = null) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val ids = listOfNotNull(deviceId, publicKeyHex).filter { it.isNotBlank() }
        try {
            nm.activeNotifications
                .filter { sbn -> ids.any { isTagFor(sbn.tag, it) } }
                .forEach { nm.cancel(it.tag, it.id) }
        } catch (e: Exception) {
            Log.w("AppNotifications", "Failed to clear notifications for a removed contact", e)
        }
    }

    /**
     * True when [tag] names [id]: either the id itself (message, proximity, missed-heartbeat
     * and pubkey-tagged alerts), or "<fence id>:<id>" (geofence alerts).
     */
    internal fun isTagFor(tag: String?, id: String): Boolean =
        tag != null && id.isNotEmpty() && (
            tag == id || tag.endsWith(":$id") ||
                // Reaction notifications; see [reactionTag].
                tag.startsWith("$id|") || tag.endsWith("|$id")
            )
}

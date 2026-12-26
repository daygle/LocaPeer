package com.locapeer.messaging

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.net.toUri
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.MessageEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.util.AppNotifications
import com.locapeer.util.QuietHours
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

private const val MAX_SHOWN = 6
private const val MAX_PREVIEW_CHARS = 200
private const val MAX_REACTION_PREVIEW_CHARS = 80

/**
 * The one notification each chat or circle has. It is always rebuilt from the conversation's
 * unread messages, so several messages show together, and an edited or deleted one is corrected.
 */
@Singleton
class MessageNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val messageDao: MessageDao,
    private val peerDao: PeerDao,
    private val circleDao: CircleDao,
    private val prefs: AppPreferences,
    private val notificationManager: NotificationManager,
) {
    /**
     * Announces a new message, unless the user muted it. Messages even from muted conversations
     * are always stored and read on screen; only the notification is suppressed. SOS never comes
     * through here.
     */
    suspend fun announce(conversationId: String, isCircle: Boolean) {
        if (!mayAnnounce(conversationId, isCircle)) return
        show(conversationId, isCircle, silent = false)
    }

    private suspend fun mayAnnounce(conversationId: String, isCircle: Boolean): Boolean {
        val settings = prefs.settings.first()
        if (!settings.messageNotificationsEnabled) return false
        if (QuietHours.isQuietNow(settings.quietHoursEnabled, settings.quietStartMinute, settings.quietEndMinute)) return false
        val muteKey = if (isCircle) AppPreferences.circleMuteKey(conversationId) else AppPreferences.peerMuteKey(conversationId)
        if (prefs.mutedConversationIds.first().contains(muteKey)) return false
        // The chat is on screen: the message is already visible (and marked read).
        if (AppNotifications.visibleConversation == conversationId) return false
        return true
    }

    /** Tells the user that [reactorPubkey] reacted to [target], one of their own messages. A
     *  removed reaction (blank [emoji]) takes the notification away again. */
    suspend fun announceReaction(target: MessageEntity, reactorPubkey: String, emoji: String) {
        val conversationId = target.peerId
        val isCircle = target.groupId != null
        // One per message and reactor, so a changed reaction replaces the earlier one.
        val tag = AppNotifications.reactionTag(conversationId, target.id, reactorPubkey)
        if (emoji.isBlank()) {
            notificationManager.cancel(tag, AppNotifications.ID_REACTION)
            return
        }
        if (!mayAnnounce(conversationId, isCircle)) return
        val name = peerDao.getPeer(reactorPubkey)?.displayName?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.fallback_unknown)
        val builder = NotificationCompat.Builder(context, AppNotifications.CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notif_message)
            .setContentTitle(name)
            .setContentText(
                context.getString(R.string.reaction_notif_body, emoji, messageSnippet(context, target).take(MAX_REACTION_PREVIEW_CHARS))
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent(conversationId, isCircle, name))
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (isCircle) builder.setSubText(circleDao.getCircle(conversationId)?.name)
        notificationManager.notify(tag, AppNotifications.ID_REACTION, builder.build())
    }

    /** Brings a notification that is still showing up to date, without a sound. */
    suspend fun refresh(conversationId: String) {
        if (!AppNotifications.isShown(context, conversationId)) return
        show(conversationId, isCircle = circleDao.getCircle(conversationId) != null, silent = true)
    }

    /** [refresh] for every conversation, after messages were deleted across them. */
    suspend fun refreshAll() = AppNotifications.shownConversations(context).forEach { refresh(it) }

    private suspend fun show(conversationId: String, isCircle: Boolean, silent: Boolean) {
        val unread = messageDao.getNewestUnread(conversationId, MAX_SHOWN).asReversed()
        if (unread.isEmpty()) {
            AppNotifications.cancelConversation(context, conversationId)
            return
        }
        // A contact with no name keeps none on the wire; name them here, in the reader's language,
        // so neither the notification nor the chat it opens reads empty.
        val unknown = context.getString(R.string.fallback_unknown)
        val senders = unread.map { it.senderPublicKeyHex }.distinct()
        val peers = peerDao.getPeers(senders).associateBy { it.deviceId }
        val names = senders.associateWith { key ->
            peers[key]?.displayName?.takeIf { it.isNotBlank() } ?: unknown
        }
        val style = NotificationCompat.MessagingStyle(
            Person.Builder().setName(context.getString(R.string.circles_owner_you)).build()
        )
        if (isCircle) {
            style.setGroupConversation(true)
            style.setConversationTitle(circleDao.getCircle(conversationId)?.name)
        }
        unread.forEach { msg ->
            val author = Person.Builder().setKey(msg.senderPublicKeyHex).setName(names[msg.senderPublicKeyHex]).build()
            style.addMessage(messageSnippet(context, msg).take(MAX_PREVIEW_CHARS), msg.timestamp, author)
        }
        val builder = NotificationCompat.Builder(context, AppNotifications.CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notif_message)
            .setStyle(style)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openIntent(conversationId, isCircle, names.values.first()))
            .setAutoCancel(true)
            .setOnlyAlertOnce(silent)
            // Hide the sender and text on a locked screen; the system shows a redacted form.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        // Tag a circle so it doesn't read as a 1:1 from someone named after the circle.
        if (isCircle) builder.setSubText(context.getString(R.string.circles_title))
        // With app lock on, nothing can be sent or changed without unlocking the app first.
        if (!prefs.settings.first().needsAppUnlock) {
            builder.addAction(replyAction(conversationId, isCircle))
            builder.addAction(markReadAction(conversationId, isCircle))
        }
        notificationManager.notify(conversationId, AppNotifications.ID_MESSAGE, builder.build())
    }

    /** Opens the chat itself, so a reply to a circle message goes to the whole circle. */
    private fun openIntent(conversationId: String, isCircle: Boolean, name: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            putExtra("navigateTo", if (isCircle) "groupchat" else "chat")
            putExtra(if (isCircle) "openCircle" else "openChat", conversationId)
            if (!isCircle) putExtra("peerName", name)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Unique per conversation: extras don't take part in PendingIntent matching, so a
            // request code collision alone would route one conversation's tap into another.
            data = "locapeer-notif://${if (isCircle) "groupchat" else "chat"}/$conversationId".toUri()
        }
        return PendingIntent.getActivity(
            context, conversationId.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun actionIntent(action: String, conversationId: String, isCircle: Boolean, mutable: Boolean): PendingIntent {
        // Explicit, so that a mutable intent can only ever reach this app's own receiver.
        val intent = Intent(context, MessageActionReceiver::class.java).setAction(action)
            .putExtra(MessageActionReceiver.EXTRA_CONVERSATION, conversationId)
            .putExtra(MessageActionReceiver.EXTRA_IS_CIRCLE, isCircle)
            .setData("locapeer-notif://action/$conversationId".toUri())
        val mutability = when {
            !mutable -> PendingIntent.FLAG_IMMUTABLE
            // The system writes the typed reply into the intent.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PendingIntent.FLAG_MUTABLE
            else -> 0
        }
        return PendingIntent.getBroadcast(
            context, conversationId.hashCode(), intent, mutability or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun replyAction(conversationId: String, isCircle: Boolean): NotificationCompat.Action {
        val label = context.getString(R.string.chat_reply)
        return NotificationCompat.Action.Builder(
            R.drawable.ic_notif_message, label,
            actionIntent(MessageActionReceiver.ACTION_REPLY, conversationId, isCircle, mutable = true)
        )
            .addRemoteInput(RemoteInput.Builder(MessageActionReceiver.KEY_REPLY).setLabel(label).build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            // Nobody can answer in the user's name from a locked phone.
            .setAuthenticationRequired(true)
            .build()
    }

    private fun markReadAction(conversationId: String, isCircle: Boolean): NotificationCompat.Action =
        NotificationCompat.Action.Builder(
            R.drawable.ic_notif_message, context.getString(R.string.conv_mark_read),
            actionIntent(MessageActionReceiver.ACTION_MARK_READ, conversationId, isCircle, mutable = false)
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .setAuthenticationRequired(true)
            .build()
}

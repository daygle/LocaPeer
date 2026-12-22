package com.locapeer.messaging

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.RemoteInput
import com.locapeer.R
import com.locapeer.data.dao.MessageDao
import com.locapeer.util.AppLocale
import com.locapeer.util.AppNotifications
import com.locapeer.util.launchForBroadcast
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MessageActionReceiverEntryPoint {
    fun messageSender(): MessageSender
    fun messageNotifier(): MessageNotifier
    fun messageDao(): MessageDao
    fun attachmentDrafts(): AttachmentDrafts
}

/** Reply and Mark Read on a message notification. */
class MessageActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION) ?: return
        val isCircle = intent.getBooleanExtra(EXTRA_IS_CIRCLE, false)
        val app = EntryPointAccessors.fromApplication(
            context.applicationContext, MessageActionReceiverEntryPoint::class.java
        )
        when (intent.action) {
            ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                if (text.isNullOrEmpty()) return
                launchForBroadcast(TAG) { reply(context, app, conversationId, isCircle, text) }
            }
            // Like "Mark Read" in the conversation list, this sends no read receipt.
            ACTION_MARK_READ -> launchForBroadcast(TAG) {
                app.messageDao().markAllReadForPeer(conversationId)
                AppNotifications.cancelConversation(context, conversationId)
            }
        }
    }

    private suspend fun reply(
        context: Context,
        app: MessageActionReceiverEntryPoint,
        conversationId: String,
        isCircle: Boolean,
        text: String,
    ) {
        var result = TextSendResult.Failed
        val sender = app.messageSender()
        if (isCircle) sender.deliverGroupMessage(conversationId, text, null) { result = it }
        else sender.deliverMessage(conversationId, text, null) { result = it }
        if (result == TextSendResult.Sent) {
            if (isCircle) app.messageDao().markAllReadForPeer(conversationId) else sender.markRead(conversationId)
            AppNotifications.cancelConversation(context, conversationId)
            return
        }
        // Keep what was typed: it waits in the chat's text field.
        val drafts = app.attachmentDrafts()
        if (drafts.typedText(conversationId).isEmpty()) drafts.setTypedText(conversationId, text)
        // Posting the notification again ends its "sending" spinner.
        app.messageNotifier().refresh(conversationId)
        val message = if (result == TextSendResult.TooLarge) R.string.chat_message_too_large
            else R.string.chat_message_send_failed
        withContext(Dispatchers.Main) {
            Toast.makeText(context, AppLocale.wrap(context).getString(message), Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "MessageActionReceiver"
        const val ACTION_REPLY = "com.locapeer.MESSAGE_REPLY"
        const val ACTION_MARK_READ = "com.locapeer.MESSAGE_MARK_READ"
        const val EXTRA_CONVERSATION = "conversation"
        const val EXTRA_IS_CIRCLE = "isCircle"
        const val KEY_REPLY = "reply"
    }
}

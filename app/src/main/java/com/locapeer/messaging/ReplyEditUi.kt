package com.locapeer.messaging

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import com.locapeer.data.entity.MessageEntity

/** What the composer is doing besides writing a new message: quoting one, or editing one. */
internal sealed interface ComposerContext {
    val target: MessageEntity

    /** The next message is sent as a reply that quotes [target]. */
    data class Reply(override val target: MessageEntity) : ComposerContext

    /** The composer holds [target]'s text, and sending replaces it. */
    data class Edit(override val target: MessageEntity) : ComposerContext
}

/**
 * The message [replyToId] quotes, loaded on demand because it is often outside the loaded page.
 * Null while there is nothing to show yet (no reply, or still loading); an empty list once the
 * quoted message is gone.
 */
@Composable
internal fun rememberQuoted(vm: MessagingViewModel, replyToId: String?): List<MessageEntity>? {
    if (replyToId == null) return null
    val flow = remember(replyToId) { vm.observeQuoted(replyToId) }
    val quoted by flow.collectAsStateWithLifecycle(initialValue = null)
    return quoted
}

/** One-line text standing in for [msg] in a quote, the composer bar or the list of chats. */
@Composable
internal fun messageSnippet(msg: MessageEntity): String {
    val ownLabel = stringResource(R.string.chat_my_location_message, "")
    val location = stringResource(R.string.chat_preview_location)
    return remember(msg.content, ownLabel, location) { messageSnippet(msg.content, ownLabel, location) }
}

/** [messageSnippet] for a notification. */
internal fun messageSnippet(context: Context, msg: MessageEntity): String = messageSnippet(
    msg.content, context.getString(R.string.chat_my_location_message, ""), context.getString(R.string.chat_preview_location)
)

/** A shared location reads as the words sent with it, or as [location], never as its long link. */
private fun messageSnippet(content: String, ownLabel: String, location: String): String {
    // Media rows already store their localized preview ("📷 Photo") as content.
    val pin = detectLocationPin(content) ?: return content
    return locationCaption(content, pin.link, ownLabel) ?: location
}

/**
 * The quoted message drawn at the top of a reply bubble. [quoted] comes from [rememberQuoted]:
 * nothing is drawn while it loads, and a deleted original says so instead of vanishing.
 */
@Composable
internal fun QuotedMessage(
    quoted: List<MessageEntity>,
    authorName: (MessageEntity) -> String,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    val original = quoted.firstOrNull()
    Row(
        modifier = modifier
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(contentColor.copy(alpha = 0.12f))
            .height(IntrinsicSize.Min)
    ) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(contentColor.copy(alpha = 0.6f))
        )
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            if (original == null) {
                Text(
                    stringResource(R.string.chat_quote_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    fontStyle = FontStyle.Italic,
                    color = contentColor.copy(alpha = 0.75f)
                )
            } else {
                Text(
                    authorName(original),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    messageSnippet(original),
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.85f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** The "Edited" mark shown beside the time of an edited message. */
@Composable
internal fun EditedLabel(contentColor: Color) {
    Text(
        stringResource(R.string.chat_edited),
        style = MaterialTheme.typography.labelSmall,
        fontStyle = FontStyle.Italic,
        color = contentColor.copy(alpha = 0.75f)
    )
    Spacer(Modifier.width(4.dp))
}

/** Bar above the text field naming the message being replied to or edited, with a cancel button. */
@Composable
internal fun ComposerContextBar(
    context: ComposerContext,
    authorName: String,
    onCancel: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (context is ComposerContext.Edit) Icons.Default.Edit else Icons.AutoMirrored.Filled.Reply,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 12.dp)
        ) {
            Text(
                if (context is ComposerContext.Edit) stringResource(R.string.chat_editing_message)
                else stringResource(R.string.chat_replying_to, authorName),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                messageSnippet(context.target),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onCancel) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_cancel))
        }
    }
}

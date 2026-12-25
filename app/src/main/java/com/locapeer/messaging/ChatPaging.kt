package com.locapeer.messaging

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.locapeer.R
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.MessageType
import com.locapeer.util.badgeCount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * How many messages a chat loads at a time. A chat opens on the newest page and loads the next
 * older one each time the user scrolls to the top, so a long history is never read (and re-read
 * on every delivery tick or read receipt) in full.
 */
internal const val CHAT_PAGE_SIZE = 200

internal data class ChatPage(
    val messages: List<MessageEntity> = emptyList(),
    val hasOlder: Boolean = false,
)

// The DAO orders the most recent rows oldest first. Keep one extra row only as a
// lookahead, so an exact multiple of the page size doesn't need another query.
internal fun Flow<List<MessageEntity>>.chatPage(limit: Int): Flow<ChatPage> = map { rows ->
    ChatPage(if (rows.size > limit) rows.takeLast(limit) else rows, rows.size > limit)
}

/**
 * Grows [limit] by a page when the list is scrolled to its top and an older row exists. [ready]
 * holds it back until the screen has done its initial jump to the newest message; before that the
 * list briefly sits at index 0. The list keeps its position by item key when older rows are added
 * above, so the reader stays where they were.
 */
@Composable
internal fun LoadOlderMessagesAtTop(
    listState: LazyListState,
    page: ChatPage,
    limit: MutableStateFlow<Int>,
    ready: Boolean,
) {
    val atTop by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    LaunchedEffect(atTop, page.messages.size, page.hasOlder, ready) {
        if (ready && atTop && page.hasOlder && page.messages.size == limit.value) limit.value += CHAT_PAGE_SIZE
    }
}

/**
 * Calls [markRead] whenever a message from someone else is on the open chat unread. Keyed on the
 * unread messages rather than the newest one: a message delivered late is sorted in above newer
 * ones, and would otherwise stay unread, with no notification either, while the user looks at it.
 */
@Composable
internal fun MarkReadWhileOpen(messages: List<MessageEntity>, markRead: () -> Unit) {
    val unread = remember(messages) { messages.filter { !it.isMine && !it.isRead }.map { it.id } }
    val currentMarkRead by rememberUpdatedState(markRead)
    LaunchedEffect(unread) { if (unread.isNotEmpty()) currentMarkRead() }
}

/**
 * [msg] with its media bytes filled in. Chat lists are queried without the (up to ~200 KB per row)
 * Base64 media so a thread reload stays cheap; each media bubble loads its own bytes by id when it
 * is shown. [cached] is a synchronous cache peek so a bubble scrolled back into view doesn't flash
 * its placeholder; [load] fetches (and caches) the bytes otherwise.
 */
@Composable
internal fun withMedia(
    msg: MessageEntity,
    cached: (String) -> String?,
    load: suspend (String) -> String?,
): MessageEntity {
    val needsMedia = msg.contentType != MessageType.TEXT && msg.mediaBase64 == null
    val media by produceState(initialValue = if (needsMedia) cached(msg.id) else null, msg.id, needsMedia) {
        if (needsMedia && value == null) value = load(msg.id)
    }
    return remember(msg, media) { if (media == null) msg else msg.copy(mediaBase64 = media) }
}

/** Rows from the end within which a chat counts as being at its newest message. */
private const val NEAR_BOTTOM_ROWS = 3

/** Messages from others that arrived after [seenId], the newest one the reader has reached. */
internal fun newSince(messages: List<MessageEntity>, seenId: String?): Int {
    if (seenId == null) return 0
    val at = messages.indexOfLast { it.id == seenId }
    return if (at < 0) 0 else messages.subList(at + 1, messages.size).count { !it.isMine }
}

/** Button back to the newest message, shown while the reader is further up. Its badge counts the
 *  messages that arrived meanwhile. */
@Composable
internal fun JumpToNewestButton(listState: LazyListState, messages: List<MessageEntity>) {
    val scope = rememberCoroutineScope()
    val nearBottom by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            last == null || last.index >= info.totalItemsCount - NEAR_BOTTOM_ROWS
        }
    }
    var seenId by remember(listState) { mutableStateOf<String?>(null) }
    val newestId = messages.lastOrNull()?.id
    LaunchedEffect(nearBottom, newestId) { if (nearBottom) seenId = newestId }
    if (nearBottom) return
    val arrived = newSince(messages, seenId)
    BadgedBox(badge = { if (arrived > 0) Badge { Text(badgeCount(arrived)) } }) {
        SmallFloatingActionButton(
            onClick = { scope.launch { if (messages.isNotEmpty()) listState.scrollToItem(messages.size - 1) } }
        ) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.chat_cd_jump_newest))
        }
    }
}

/**
 * Opens a chat at [messageId], a search result: loads far enough back, then scrolls there once.
 * [ready] is true after the screen's own jump to the newest message, which this must follow.
 */
@Composable
internal fun OpenAtMessage(
    messageId: String?,
    listState: LazyListState,
    messages: List<MessageEntity>,
    limit: MutableStateFlow<Int>,
    ready: Boolean,
    messagesBackTo: suspend (String) -> Int,
) {
    if (messageId == null) return
    var done by rememberSaveable(messageId) { mutableStateOf(false) }
    if (done) return
    LaunchedEffect(messageId) {
        val needed = messagesBackTo(messageId)
        // Deleted since the search.
        if (needed == 0) done = true
        if (needed > limit.value) limit.value = needed + CHAT_PAGE_SIZE
    }
    val index = messages.indexOfFirst { it.id == messageId }
    LaunchedEffect(ready, index >= 0) {
        if (ready && index >= 0) {
            listState.scrollToItem(index)
            done = true
        }
    }
}

package com.locapeer.circles

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.*
import com.locapeer.ui.theme.BubbleColor
import com.locapeer.ui.theme.bubbleBackground
import com.locapeer.ui.theme.bubbleContent
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flatMapLatest
import com.locapeer.messaging.CHAT_PAGE_SIZE
import com.locapeer.messaging.LoadOlderMessagesAtTop
import com.locapeer.messaging.ChatPage
import com.locapeer.messaging.chatPage
import com.locapeer.messaging.withMedia
import com.locapeer.ui.components.VisibleConversation
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.data.dao.MessageReactionWithName
import com.locapeer.data.entity.CircleReceiptEntity
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.overallState
import com.locapeer.data.entity.MessageType
import com.locapeer.messaging.TextSendResult
import com.locapeer.messaging.ChatInputBar
import com.locapeer.messaging.DeleteMessageDialog
import com.locapeer.messaging.FileMessageContent
import com.locapeer.messaging.ImageMessageContent
import com.locapeer.messaging.ImageViewerDialog
import com.locapeer.messaging.DayHeading
import com.locapeer.messaging.DeliveryStatusSheet
import com.locapeer.messaging.MessageStatus
import com.locapeer.messaging.JumpToNewestButton
import com.locapeer.messaging.OpenAtMessage
import com.locapeer.messaging.TextMessageContent
import com.locapeer.util.DisplayFormat
import com.locapeer.messaging.rememberAttachmentActions
import com.locapeer.messaging.rememberAttachmentSaver
import com.locapeer.messaging.MediaUtils
import com.locapeer.messaging.MessageActionsSheet
import com.locapeer.messaging.MessagingViewModel
import com.locapeer.messaging.ReactionChip
import com.locapeer.messaging.RecordTarget
import com.locapeer.messaging.VoiceMessageContent
import com.locapeer.messaging.detectLocationPin
import com.locapeer.messaging.ComposerContext
import com.locapeer.messaging.EditedLabel
import com.locapeer.messaging.QuotedMessage
import com.locapeer.messaging.canEditMessage
import com.locapeer.messaging.rememberQuoted
import com.locapeer.messaging.wireMessageId
import android.widget.Toast

@OptIn(ExperimentalMaterial3Api::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
fun GroupChatScreen(
    circleId: String,
    onNavigateBack: () -> Unit,
    onNavigateToMap: (Double, Double) -> Unit = { _, _ -> },
    onManageMembers: (String) -> Unit = {},
    openMessageId: String? = null,
    vm: MessagingViewModel = hiltViewModel(),
    circlesVm: CirclesViewModel = hiltViewModel()
) {
    val circle by remember(circleId) { vm.observeCircle(circleId) }.collectAsStateWithLifecycle(initialValue = null)
    // Paged like the 1:1 chat: newest page first, older ones as the user scrolls to the top.
    val messageLimit = remember(circleId) { kotlinx.coroutines.flow.MutableStateFlow(CHAT_PAGE_SIZE) }
    val page by remember(circleId) {
        messageLimit.flatMapLatest { vm.getGroupMessages(circleId, it + 1).chatPage(it) }
    }.collectAsStateWithLifecycle(initialValue = ChatPage())
    val messages = page.messages
    val members by remember(circleId) { circlesVm.observeMembers(circleId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val peers by vm.peers.collectAsStateWithLifecycle()
    val myPub by vm.myPubkeyHex.collectAsStateWithLifecycle()
    val isRecording by vm.isRecording.collectAsStateWithLifecycle()
    val playingMessageId by vm.playingMessageId.collectAsStateWithLifecycle()
    val nameByPubkey = remember(peers) { peers.associate { it.deviceId to it.displayName } }
    // Only the owner may rename the circle or change its members; a non-owner opens the member
    // screen read-only, so the menu entry reads "View members" for them.
    val canEditCircle = circlesVm.canEditCircle(circle, myPub)
    // Only the recorded creator can disband the circle on every member's device: a legacy circle
    // with a blank creator has nobody whose signature the members could verify.
    val isOwner = circle?.creatorPubkey?.let { it.isNotBlank() && it.equals(myPub, ignoreCase = true) } == true

    var inputText by remember(circleId) { mutableStateOf(vm.drafts.typedText(circleId)) }
    var sendingText by remember(circleId) { mutableStateOf(false) }
    var textError by remember(circleId) { mutableStateOf<TextSendResult?>(null) }
    // A reply or edit in progress; both are cleared once the message goes out.
    var composerContext by remember(circleId) { mutableStateOf<ComposerContext?>(null) }
    val youLabel = stringResource(R.string.circles_owner_you)
    val unknownLabel = stringResource(R.string.fallback_unknown)
    val quoteAuthor: (MessageEntity) -> String = {
        if (it.isMine) youLabel else nameByPubkey[it.senderPublicKeyHex] ?: unknownLabel
    }
    fun startComposer(next: ComposerContext) {
        // Leaving an edit drops its text; an edit starts from the message's current text.
        if (composerContext is ComposerContext.Edit) inputText = vm.drafts.typedText(circleId)
        if (next is ComposerContext.Edit) inputText = next.target.content
        textError = null
        composerContext = next
    }
    var showMenu by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showLeaveDialog by remember { mutableStateOf(false) }
    // Message the user is about to delete via long-press or left-swipe. Both gestures
    // converge on the same AlertDialog so the delete options stay identical to 1:1 chat.
    var pendingDeleteMsg by remember { mutableStateOf<MessageEntity?>(null) }
    // Message whose long-press reaction/delete sheet is open. Same sheet as the 1:1 chat, so
    // reactions work identically in circles (and are fanned out to every member).
    var actionsMsg by remember { mutableStateOf<MessageEntity?>(null) }

    val saveAttachment = rememberAttachmentSaver(vm)

    actionsMsg?.let { msg ->
        MessageActionsSheet(
            msg = msg,
            onReact = { emoji ->
                vm.setReaction(msg, if (msg.reaction == emoji) null else emoji)
                actionsMsg = null
            },
            onSave = { actionsMsg = null; saveAttachment(msg) },
            onDelete = { actionsMsg = null; pendingDeleteMsg = msg },
            onDismiss = { actionsMsg = null },
            // Only a message the other members also hold can be quoted or edited.
            onReply = if (wireMessageId(msg).isNullOrBlank()) null
                else { { actionsMsg = null; startComposer(ComposerContext.Reply(msg)) } },
            onEdit = if (!canEditMessage(msg, detectLocationPin(msg.content) != null)) null
                else { { actionsMsg = null; startComposer(ComposerContext.Edit(msg)) } }
        )
    }
    // Used by the full-screen image viewer dialog below. Persists across recompositions
    // but is screen-local; circles share no global viewer state with 1:1 chat (a viewer only
    // covers the chat that opened it).
    var fullscreenImage by remember { mutableStateOf<MessageEntity?>(null) }
    // Kept outside the screen, so the text survives leaving the chat and turning the phone.
    SideEffect {
        if (composerContext !is ComposerContext.Edit) vm.drafts.setTypedText(circleId, inputText)
    }
    val listState = rememberLazyListState()
    val circleName = circle?.name ?: stringResource(R.string.circles_title)
    val mutedConversations by vm.mutedConversations.collectAsStateWithLifecycle()
    // Same bubble colour preference as 1:1 chats, so the setting is consistent everywhere.
    val appSettings by vm.appSettings.collectAsStateWithLifecycle()
    val bubbleColor = BubbleColor.fromId(appSettings?.bubbleColor)
    // Circle reactions: message id -> every member's emoji, with the reactor's name resolved.
    val reactionsByMessage by remember(circleId) { vm.observeGroupReactions(circleId) }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    // How far each member's copy of the user's own messages got.
    val receiptsByMessage by remember(circleId) { vm.observeCircleReceipts(circleId) }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val isCircleMuted = com.locapeer.settings.AppPreferences.circleMuteKey(circleId) in mutedConversations

    val context = LocalContext.current

    val attachments = rememberAttachmentActions(vm, circleId, RecordTarget.Circle(circleId)) { text ->
        inputText = if (inputText.isBlank()) text else "$inputText\n$text"
    }

    // ViewModel emits already-localized strings, so no LocalContext resource read happens here.
    LaunchedEffect(Unit) {
        vm.mediaError.collect { message -> Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    // Mic permission gate - circles follow the same 1:1 pattern: probe at the moment of the
    // tap (not at first message) so the prompt only shows if the user explicitly opts in.
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) vm.startRecording(RecordTarget.Circle(circleId)) }

    val onStartRecording: () -> Unit = {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // Stamp Circle so stopRecordingAndSend() routes to the circle fan-out pipeline.
        if (granted) vm.startRecording(RecordTarget.Circle(circleId))
        else micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    fullscreenImage?.let { msg ->
        ImageViewerDialog(
            base64 = msg.mediaBase64.orEmpty(),
            onSave = { saveAttachment(msg) },
            onDismiss = { fullscreenImage = null }
        )
    }

    VisibleConversation(circleId)
    LaunchedEffect(circleId) { vm.markReadGroup(circleId) }
    // Keyed on the newest message, not the list size: loading an older page grows the list at
    // the top, and following that as an "arrival" would yank the reader to the bottom.
    var previousNewestId by remember(circleId) { mutableStateOf<String?>(null) }
    LaunchedEffect(messages.lastOrNull()?.id) {
        if (messages.isEmpty()) return@LaunchedEffect
        // Also mark messages arriving while the screen is open, otherwise a circle the user is
        // actively reading still accrues an unread badge for later.
        vm.markReadGroup(circleId)
        // Follow only from the bottom: every message used to yank the list down, so reading back
        // through the circle's history was interrupted by any incoming message.
        val nearBottom = listState.layoutInfo.visibleItemsInfo.lastOrNull()
            ?.let { it.index >= messages.size - 3 } ?: false
        // A message the user just sent always brings them to the bottom, wherever they were.
        val sentByMe = previousNewestId != null && messages.last().isMine
        when {
            previousNewestId == null -> listState.scrollToItem(messages.size - 1)
            nearBottom || sentByMe -> listState.animateScrollToItem(messages.size - 1)
        }
        previousNewestId = messages.last().id
    }
    LoadOlderMessagesAtTop(listState, page, messageLimit, ready = previousNewestId != null)
    OpenAtMessage(openMessageId, listState, messages, messageLimit, ready = previousNewestId != null) {
        vm.messagesBackTo(circleId, it)
    }

    // Owner delete: choose between removing the circle on this device only (the original
    // behaviour) and disbanding it for every member. Non-owners never reach this dialog - they
    // "Leave" instead, which notifies the owner to drop them from the membership.
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            icon = { Icon(Icons.Default.DeleteSweep, contentDescription = null) },
            title = { Text(stringResource(R.string.circles_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.conv_delete_message, circleName))
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_delete_locally_sub)) },
                        modifier = Modifier.clickable {
                            // Removes the circle, its membership rows and its whole message thread
                            // here; the other members keep their copies.
                            circlesVm.deleteCircle(circleId)
                            showDeleteDialog = false
                            onNavigateBack()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_locally)) }
                    if (isOwner) {
                        ListItem(
                            supportingContent = { Text(stringResource(R.string.circles_delete_everywhere_sub)) },
                            modifier = Modifier.clickable {
                                // Notifies every member (CIRCLE_DISBAND) and then removes our copy.
                                vm.disbandCircle(circleId)
                                showDeleteDialog = false
                                onNavigateBack()
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                        ) {
                            Text(
                                stringResource(R.string.circles_delete_everywhere),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    // Leave dialog (non-owners). Notifies the owner (who drops you from the circle) and removes your
    // local copy; the two options mirror the message-delete menu - keep your sent messages on the
    // other members' devices, or delete them there too (NIP-09, your own messages only).
    if (showLeaveDialog) {
        AlertDialog(
            onDismissRequest = { showLeaveDialog = false },
            icon = { Icon(Icons.Default.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.circles_leave_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.circles_leave_message, circleName))
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.circles_leave_local_sub)) },
                        modifier = Modifier.clickable {
                            vm.leaveCircle(circleId, alsoDeleteRemote = false)
                            showLeaveDialog = false
                            onNavigateBack()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.circles_leave_local)) }
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.circles_leave_remote_sub)) },
                        modifier = Modifier.clickable {
                            vm.leaveCircle(circleId, alsoDeleteRemote = true)
                            showLeaveDialog = false
                            onNavigateBack()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.circles_leave_remote)) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showLeaveDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    // Long-press or left-swipe opens the shared 1:1 delete dialog, so both chats offer the same
    // options and wording. "Delete from contact" / "Delete both" only show for messages I sent
    // (NIP-09 remote deletion is sender-only); a row with no tracked relay event id falls through
    // to deleteMessageFromRemote's defensive no-op.
    pendingDeleteMsg?.let { msg ->
        DeleteMessageDialog(
            msg = msg,
            onDeleteLocal = { vm.deleteMessage(msg) },
            onDeleteRemote = { vm.deleteMessageFromRemote(msg) },
            onDismiss = { pendingDeleteMsg = null }
        )
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        floatingActionButton = { JumpToNewestButton(listState, messages) },
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.tertiaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Group,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        // Weighted so the name has a bounded width to ellipsize into: inside a
                        // Row a child is measured unbounded, so maxLines alone would still let a
                        // long circle name squeeze the options menu off the bar.
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                circleName,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                stringResource(R.string.circles_member_count, members.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.chat_cd_options))
                        }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(
                                        if (canEditCircle) R.string.circles_manage_members
                                        else R.string.circles_view_members
                                    ))
                                },
                                leadingIcon = { Icon(Icons.Default.Group, null) },
                                onClick = { showMenu = false; onManageMembers(circleId) }
                            )
                            // Note: no "Share Location" entry here - the chat input bar's location
                            // button (onLocationShare below) already covers sharing a location with
                            // the circle, so the menu doesn't duplicate it.
                            // Archive/unarchive parity with ChatScreen's 1:1 options menu. The
                            // circle drops off (or returns to) the Circles tab; archived circles
                            // live on the Archived tab of the Messages screen.
                            val isCircleArchived = circle?.isArchived ?: false
                            DropdownMenuItem(
                                text = { Text(if (isCircleArchived) stringResource(R.string.conv_unarchive) else stringResource(R.string.conv_archive)) },
                                leadingIcon = { Icon(if (isCircleArchived) Icons.Default.Unarchive else Icons.Default.Archive, null) },
                                onClick = {
                                    showMenu = false
                                    vm.archiveCircle(circleId, !isCircleArchived)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(if (isCircleMuted) stringResource(R.string.conv_unmute) else stringResource(R.string.conv_mute)) },
                                leadingIcon = { Icon(if (isCircleMuted) Icons.Default.Notifications else Icons.Default.NotificationsOff, null) },
                                onClick = {
                                    showMenu = false
                                    vm.setCircleMuted(circleId, !isCircleMuted)
                                }
                            )
                            HorizontalDivider()
                            // Owner (or a legacy circle with no recorded owner) disbands their copy
                            // via "Delete Circle"; a non-owner member "Leaves" - which notifies the
                            // owner to drop them and removes their local copy. Wait for the circle
                            // and our pubkey to load so the menu never offers the wrong action.
                            if (circle != null && myPub.isNotBlank()) {
                                if (canEditCircle) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.circles_delete), color = MaterialTheme.colorScheme.error) },
                                        leadingIcon = { Icon(Icons.Default.DeleteSweep, null, tint = MaterialTheme.colorScheme.error) },
                                        onClick = { showMenu = false; showDeleteDialog = true }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.circles_leave), color = MaterialTheme.colorScheme.error) },
                                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.Logout, null, tint = MaterialTheme.colorScheme.error) },
                                        onClick = { showMenu = false; showLeaveDialog = true }
                                    )
                                }
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            // Shared with ChatScreen 1:1 input. Wraps the same Surface + Row layout so the
            // bottom bar in circles and 1:1 chats feel identical, including the recording
            // state UI (close/mic-stop row) and the replace-mic-with-send mental model.
            Surface(shadowElevation = 4.dp) {
                ChatInputBar(
                    value = inputText,
                    onValueChange = {
                        inputText = it
                        textError = null
                    },
                    onSend = {
                        if (!sendingText && inputText.isNotBlank()) {
                            val draft = inputText
                            val sentContext = composerContext
                            sendingText = true
                            val onResult: (TextSendResult) -> Unit = { result ->
                                // Also when this screen is already gone: a sent message must not
                                // come back as unsent text.
                                if (result == TextSendResult.Sent && vm.drafts.typedText(circleId) == draft) {
                                    vm.drafts.setTypedText(circleId, "")
                                }
                                if (inputText == draft) {
                                    if (result == TextSendResult.Sent) {
                                        // An edit never touched the unsent text; bring that back.
                                        val wasEdit = sentContext is ComposerContext.Edit
                                        inputText = if (wasEdit) vm.drafts.typedText(circleId) else ""
                                        if (composerContext == sentContext) composerContext = null
                                    }
                                    textError = result.takeUnless { it == TextSendResult.Sent }
                                }
                                sendingText = false
                            }
                            when (sentContext) {
                                is ComposerContext.Edit -> vm.editMessage(sentContext.target, draft, onResult)
                                else -> vm.sendGroupMessage(circleId, draft.trim(), sentContext?.target, onResult)
                            }
                        }
                    },
                    sendEnabled = !sendingText,
                    textError = textError,
                    composerContext = composerContext,
                    composerAuthor = composerContext?.target?.let(quoteAuthor).orEmpty(),
                    onCancelContext = {
                        if (composerContext is ComposerContext.Edit) inputText = vm.drafts.typedText(circleId)
                        composerContext = null
                        textError = null
                    },
                    onLocationShare = { vm.sendGroupLocation(circleId) },
                    onAttachImage = attachments.pickPhoto,
                    onTakePhoto = attachments.takePhoto,
                    onAttachFile = attachments.pickFile,
                    isRecording = isRecording,
                    recordStartMs = vm.recordStartMs,
                    onStartRecording = onStartRecording,
                    onStopSendRecording = { vm.stopRecordingAndSend() },
                    onCancelRecording = { vm.cancelRecording() },
                )
            }
        }
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            items(messages.size, key = { messages[it].id }) { index ->
                val row = messages[index]
                val previous = messages.getOrNull(index - 1)
                if (previous == null || DisplayFormat.isDifferentDay(previous.timestamp, row.timestamp)) {
                    DayHeading(row.timestamp)
                }
                // Rows arrive without media bytes; the bubble's own are loaded on demand.
                val msg = withMedia(row, vm::cachedMedia, vm::loadMedia)
                SwipeToDeleteGroupMessage(
                    msg = msg,
                    senderName = nameByPubkey[msg.senderPublicKeyHex] ?: stringResource(R.string.fallback_unknown),
                    myPubkey = myPub,
                    // Both the swipe gesture and the long-press call onLongPressRequest, which
                    // opens the message actions sheet (reactions and delete).
                    onLongPressRequest = { actionsMsg = msg },
                    onNavigateToMap = onNavigateToMap,
                    bubbleColor = bubbleColor,
                    reactions = reactionsByMessage[msg.id].orEmpty(),
                    receipts = receiptsByMessage[msg.id].orEmpty(),
                    memberName = { nameByPubkey[it]?.takeIf { name -> name.isNotBlank() } },
                    onRetry = { vm.retryMessage(msg) },
                    // Single global playingMessageId in MessagingViewModel means a user can only
                    // hear one voice note at a time across 1:1 and circle chats - this is what we
                    // want so audio doesn't overlap.
                    isPlaying = playingMessageId == msg.id,
                    onToggleAudio = { b64 -> vm.toggleAudioPlayback(msg.id, b64) },
                    onViewImage = { fullscreenImage = msg },
                    onOpenFile = { vm.openFile(msg) },
                    quoted = rememberQuoted(vm, msg.replyToId),
                    quoteAuthor = quoteAuthor,
                )
            }
        }
    }
}

/**
 * Bubble for a single circle message. Mirrors `MessageBubble` (1:1) but adds the
 * sender-name label for incoming messages, since circles can have multiple participants
 * and the recipient needs to know who said what. IMAGE / AUDIO / TEXT / location-pin all
 * route through shared helpers so the rendering stays consistent across chat surfaces.
 *
 * Long-press is intentionally NOT wired on the bubble Box itself. The `SwipeToDismissBox`
 * wrapper in [SwipeToDeleteGroupMessage] has its own `pointerInput` that intercepts
 * press-down events for swipe detection, and that pointer-input capture interferes with
 * `combinedClickable` long-press on a nested Box. Long-press is owned by the wrapper's
 * outer Box (above the swipe detector), which covers the entire row including the
 * empty space around a narrow bubble. Clickable targets inside the bubble (image / voice
 * / location pin) still get their own taps via nested `Modifier.clickable` handlers.
 */
@Composable
private fun GroupMessageBubble(
    msg: MessageEntity,
    senderName: String,
    myPubkey: String = "",
    bubbleColor: BubbleColor = BubbleColor.DEFAULT,
    reactions: List<MessageReactionWithName> = emptyList(),
    receipts: List<CircleReceiptEntity> = emptyList(),
    memberName: (String) -> String? = { null },
    onRetry: () -> Unit = {},
    onNavigateToMap: (Double, Double) -> Unit,
    isPlaying: Boolean,
    onToggleAudio: (String) -> Unit,
    onViewImage: (String) -> Unit,
    onOpenFile: () -> Unit,
    quoted: List<MessageEntity>? = null,
    quoteAuthor: (MessageEntity) -> String = { "" },
) {
    val alignment = if (msg.isMine) Alignment.End else Alignment.Start
    val bubbleBg = bubbleBackground(msg.isMine, bubbleColor)
    // Body and timestamp share this colour so both stay readable on the user-picked
    // bubble colours as well as the theme default.
    val contentColor = bubbleContent(msg.isMine, bubbleColor)
    // Opened by the "+N" chip: the capped chip row never hides who reacted with what.
    var showAllReactions by remember(msg.id) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = alignment) {
        Box(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .background(
                    bubbleBg,
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (msg.isMine) 16.dp else 4.dp,
                        bottomEnd = if (msg.isMine) 4.dp else 16.dp
                    )
                )
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // Note: long-press is NOT wired here on the bubble Box. The `SwipeToDismissBox`
            // wrapper above has its own `pointerInput` that intercepts press-down events to
            // implement its drag detection, and that pointer-input capture interferes with
            // `combinedClickable` long-press detection on a nested Box. Long-press is owned
            // by the wrapper (an outer Box wrapping the SwipeToDismissBox) so it lives
            // *above* the swipe detector's pointer-input capture. Clickable targets within
            // the bubble (image / voice / location pin) still get taps via their own nested
            // `Modifier.clickable`.
            //
            Column {
                if (!msg.isMine) {
                    Text(
                        senderName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                quoted?.let { QuotedMessage(it, quoteAuthor, contentColor) }
                when (msg.contentType) {
                    MessageType.IMAGE -> {
                        msg.mediaBase64?.let { b64 ->
                            ImageMessageContent(
                                base64 = b64,
                                onView = { onViewImage(b64) },
                            )
                        } ?: Text(if (msg.mediaCaption == null) msg.content else "📷", color = contentColor)
                    }
                    MessageType.AUDIO -> {
                        msg.mediaBase64?.let { b64 ->
                            VoiceMessageContent(
                                base64 = b64,
                                durationMs = msg.mediaDurationMs,
                                isPlaying = isPlaying,
                                contentColor = contentColor,
                                onToggle = { onToggleAudio(b64) },
                            )
                        } ?: Text(msg.content, color = contentColor)
                    }
                    MessageType.FILE -> FileMessageContent(
                        filename = msg.mediaFilename,
                        sizeBytes = msg.mediaBase64?.let { MediaUtils.approxDecodedSize(it) },
                        contentColor = contentColor,
                        onOpen = onOpenFile,
                    )
                    else -> TextMessageContent(msg.content, contentColor, onNavigateToMap)
                }
                msg.mediaCaption?.let { TextMessageContent(it, contentColor, onNavigateToMap) }
                // Messages sent before statuses existed have no receipts, so no status is claimed.
                val status = if (msg.isMine) receipts.overallState() else null
                var statusOpen by remember(msg.id) { mutableStateOf(false) }
                Row(
                    modifier = Modifier.align(Alignment.End)
                        .then(if (status != null) Modifier.clickable { statusOpen = true } else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (msg.editedAt != null) EditedLabel(contentColor)
                    Text(
                        com.locapeer.util.DisplayFormat.timeOfDay(msg.timestamp),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.7f)
                    )
                    if (status != null) MessageStatus(status, contentColor)
                }
                if (statusOpen && status != null) {
                    val unknown = stringResource(R.string.fallback_unknown)
                    DeliveryStatusSheet(
                        status,
                        onRetry,
                        members = receipts.map { (memberName(it.memberPubkey) ?: unknown) to it.state }
                            .sortedBy { it.first.lowercase() }
                    ) { statusOpen = false }
                }
                if (reactions.isNotEmpty()) {
                    CircleReactionRow(
                        reactions = reactions,
                        myPubkey = myPubkey,
                        onShowAll = { showAllReactions = true },
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp)
                    )
                }
            }
        }
    }

    if (showAllReactions) {
        CircleReactionsDialog(
            reactions = reactions,
            myPubkey = myPubkey,
            onDismiss = { showAllReactions = false }
        )
    }
}

/**
 * One chip per distinct emoji with the members who picked it ("👍 Alex, Sam +1"). The row wraps
 * and keeps at most [MAX_REACTION_CHIPS] chips, folding the rest into a "+N" chip, so a message
 * that several people reacted to with different emoji stays readable inside the bubble's width.
 */
@Composable
private fun CircleReactionRow(
    reactions: List<MessageReactionWithName>,
    onShowAll: () -> Unit,
    modifier: Modifier = Modifier,
    myPubkey: String = ""
) {
    val byEmoji = reactions.groupBy { it.emoji }.toList()
    val shown = byEmoji.take(MAX_REACTION_CHIPS)
    val hidden = byEmoji.size - shown.size
    val youLabel = stringResource(R.string.circles_owner_you)
    val unknownLabel = stringResource(R.string.fallback_unknown)
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        shown.forEach { (emoji, rows) ->
            // This device's own reaction has no `peers` row (the join only covers contacts), so
            // name it "You". Anyone else we can no longer name (contact removed since they
            // reacted, or an empty display name) reads as the same localized "Unknown" the
            // bubble header uses - a raw pubkey prefix such as "e90423" means nothing to a
            // reader. Duplicate labels collapse so a chip never says "Unknown, Unknown".
            val names = rows.map { row ->
                when {
                    row.reactorPubkey == myPubkey -> youLabel
                    row.reactorName.isNotBlank() -> row.reactorName
                    else -> unknownLabel
                }
            }.distinct()
            // Count reactors, not labels: names shared by two people still fold into "+N".
            val label = if (rows.size <= 2) {
                names.joinToString(", ")
            } else {
                names.take(2).joinToString(", ") + " +" + (rows.size - 2)
            }
            ReactionChip(emoji = "$emoji $label")
        }
        if (hidden > 0) {
            ReactionChip(
                emoji = "+$hidden",
                contentDescription = stringResource(R.string.chat_cd_show_all_reactions),
                onClick = onShowAll
            )
        }
    }
}

/** Distinct emoji shown before the remaining ones fold into a single "+N" chip. */
private const val MAX_REACTION_CHIPS = 3

/**
 * Every reactor and their emoji for one message, opened from the "+N" chip so the capped chip row
 * never hides who reacted with what.
 */
@Composable
private fun CircleReactionsDialog(
    reactions: List<MessageReactionWithName>,
    myPubkey: String,
    onDismiss: () -> Unit
) {
    // Same label rules as the chip row, so the expanded list names you too.
    val youLabel = stringResource(R.string.circles_owner_you)
    val unknownLabel = stringResource(R.string.fallback_unknown)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.circle_reactions_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                reactions.groupBy { it.emoji }.forEach { (emoji, rows) ->
                    rows.forEach { row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(emoji, style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when {
                                    row.reactorPubkey == myPubkey -> youLabel
                                    row.reactorName.isNotBlank() -> row.reactorName
                                    else -> unknownLabel
                                },
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.circle_reactions_close))
            }
        }
    )
}

/**
 * Wraps a [GroupMessageBubble] with `SwipeToDismissBox` (left-only) plus the bubble's own
 * long-press. Both gestures flip [onLongPressRequest] inside the parent which surfaces the
 * single delete AlertDialog. Same UX as ChatScreen's `SwipeToDeleteMessage` for 1:1 chats -
 * the only divergence is the wrapped bubble (GroupMessageBubble vs MessageBubble). Keeping
 * these mirrored rather than extracting a shared helper avoids cross-package coupling.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun SwipeToDeleteGroupMessage(
    msg: MessageEntity,
    senderName: String,
    myPubkey: String = "",
    onLongPressRequest: () -> Unit,
    onNavigateToMap: (Double, Double) -> Unit,
    isPlaying: Boolean = false,
    onToggleAudio: (String) -> Unit = {},
    onViewImage: (String) -> Unit = {},
    onOpenFile: () -> Unit = {},
    bubbleColor: BubbleColor = BubbleColor.DEFAULT,
    reactions: List<MessageReactionWithName> = emptyList(),
    receipts: List<CircleReceiptEntity> = emptyList(),
    memberName: (String) -> String? = { null },
    onRetry: () -> Unit = {},
    quoted: List<MessageEntity>? = null,
    quoteAuthor: (MessageEntity) -> String = { "" }
) {
    val dismissState = rememberSwipeToDismissBoxState(
        positionalThreshold = { it * 0.4f }
    )

    // Swipe-to-end (leftward) opens the same handler as long-press. Snap back so the bubble
    // is visible while the AlertDialog is on top - the user must pick an option explicitly,
    // matching ChatScreen's behaviour.
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
            onLongPressRequest()
            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            val alignment = Alignment.CenterEnd
            val color = MaterialTheme.colorScheme.errorContainer
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(color, RoundedCornerShape(12.dp))
                    .padding(horizontal = 20.dp),
                contentAlignment = alignment
            ) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    ) {
        // Outer Box wrapping the SwipeToDismissBox's CONTENT slot (not its background).
        // `.fillMaxWidth()` makes the long-press hit area cover the whole row, including
        // the empty space around a narrow bubble, and `combinedClickable` lives OUTSIDE
        // the SwipeToDismissBox's `pointerInput` capture so long-press isn't intercepted
        // by the swipe detector. Inner-content taps (image / voice / location pin) still
        // route through their own nested `Modifier.clickable`.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = {}, onLongClick = onLongPressRequest)
                .background(MaterialTheme.colorScheme.surface)
        ) {
            GroupMessageBubble(
                msg = msg,
                senderName = senderName,
                myPubkey = myPubkey,
                bubbleColor = bubbleColor,
                reactions = reactions,
                receipts = receipts,
                memberName = memberName,
                onRetry = onRetry,
                onNavigateToMap = onNavigateToMap,
                isPlaying = isPlaying,
                onToggleAudio = onToggleAudio,
                onViewImage = onViewImage,
                onOpenFile = onOpenFile,
                quoted = quoted,
                quoteAuthor = quoteAuthor
            )
        }
    }
}

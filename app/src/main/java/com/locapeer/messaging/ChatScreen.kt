package com.locapeer.messaging

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flatMapLatest
import com.locapeer.ui.components.VisibleConversation
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.locapeer.data.entity.MessageType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.locapeer.ui.theme.BubbleColor
import com.locapeer.util.DisplayFormat
import com.locapeer.ui.theme.bubbleBackground
import com.locapeer.ui.theme.bubbleContent
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.data.entity.DeliveryState
import com.locapeer.data.entity.MessageEntity
import com.locapeer.ui.components.rememberRelativeTimeClock
import android.content.Intent
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.annotation.StringRes
import kotlinx.coroutines.delay
import android.widget.Toast
import androidx.core.net.toUri
import android.util.Patterns

@OptIn(ExperimentalMaterial3Api::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
fun ChatScreen(
    peerId: String,
    onNavigateBack: () -> Unit,
    onNavigateToMap: (Double, Double) -> Unit = { _, _ -> },
    openMessageId: String? = null,
    vm: MessagingViewModel = hiltViewModel()
) {
    // The newest page first; scrolling to the top raises the limit (see LoadOlderMessagesAtTop).
    // flatMapLatest keeps showing the current page until the bigger one arrives, so the list
    // never flashes empty while it grows.
    val messageLimit = remember(peerId) { kotlinx.coroutines.flow.MutableStateFlow(CHAT_PAGE_SIZE) }
    val messagesFlow = remember(peerId) { messageLimit.flatMapLatest { vm.getMessages(peerId, it + 1).chatPage(it) } }
    val page by messagesFlow.collectAsStateWithLifecycle(initialValue = ChatPage())
    val messages = page.messages
    val typingPeers by vm.typingPeers.collectAsStateWithLifecycle()
    val isPeerTyping = typingPeers.containsKey(peerId)
    val peerFlow = remember(peerId) { vm.observePeer(peerId) }
    val peer by peerFlow.collectAsStateWithLifecycle(initialValue = null)
    val peerName = peer?.displayName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.fallback_unknown)
    // Latest fix from this contact, shown as "last seen" under their name in the top bar.
    val lastHeartbeat by remember(peerId) { vm.observeLastHeartbeat(peerId) }
        .collectAsStateWithLifecycle(initialValue = null)
    // Read only by the "last seen" line, so a contact who goes quiet stops showing "just now".
    val relativeTimeClock = rememberRelativeTimeClock()
    val appSettings by vm.appSettings.collectAsStateWithLifecycle()
    val bubbleColor = BubbleColor.fromId(appSettings?.bubbleColor)
    val messagingEnabled = peer?.messagingEnabled ?: true
    val outdatedContacts by vm.outdatedContacts.collectAsStateWithLifecycle()
    val needsAppUpdate = peerId.lowercase() in outdatedContacts
    val mustUpdateFor by vm.mustUpdateFor.collectAsStateWithLifecycle()
    val weMustUpdate = peerId.lowercase() in mustUpdateFor
    val isArchived = peer?.isArchived ?: false
    val mutedConversations by vm.mutedConversations.collectAsStateWithLifecycle()
    val isPeerMuted = com.locapeer.settings.AppPreferences.peerMuteKey(peerId) in mutedConversations
    var inputText by remember(peerId) { mutableStateOf(vm.drafts.typedText(peerId)) }
    var sendingText by remember(peerId) { mutableStateOf(false) }
    var textError by remember(peerId) { mutableStateOf<TextSendResult?>(null) }
    // A reply or edit in progress; both are cleared once the message goes out.
    var composerContext by remember(peerId) { mutableStateOf<ComposerContext?>(null) }
    val youLabel = stringResource(R.string.circles_owner_you)
    val quoteAuthor: (MessageEntity) -> String = { if (it.isMine) youLabel else peerName }
    fun startComposer(next: ComposerContext) {
        // Leaving an edit drops its text; an edit starts from the message's current text.
        if (composerContext is ComposerContext.Edit) inputText = vm.drafts.typedText(peerId)
        if (next is ComposerContext.Edit) inputText = next.target.content
        textError = null
        composerContext = next
    }
    // Kept outside the screen, so the text survives leaving the chat and turning the phone.
    SideEffect {
        if (composerContext !is ComposerContext.Edit) vm.drafts.setTypedText(peerId, inputText)
    }
    val listState = rememberLazyListState()
    var showOptionsMenu by remember { mutableStateOf(false) }
    var showDeleteConversationDialog by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val isRecording by vm.isRecording.collectAsStateWithLifecycle()
    val playingMessageId by vm.playingMessageId.collectAsStateWithLifecycle()
    var fullscreenImage by remember { mutableStateOf<MessageEntity?>(null) }

    val attachments = rememberAttachmentActions(vm, peerId, RecordTarget.Peer(peerId)) { text ->
        inputText = if (inputText.isBlank()) text else "$inputText\n$text"
    }

    // Surface attachment errors as a Toast. The
    // message is already localized by the ViewModel, so no LocalContext resource read happens here.
    LaunchedEffect(Unit) {
        vm.mediaError.collect { message -> Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) vm.startRecording(RecordTarget.Peer(peerId)) }

    val onStartRecording: () -> Unit = {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // 1:1 chats stamp Peer(id); circle chats stamp Circle(id). The ViewModel stores this
        // key internally so stopRecordingAndSend() can dispatch to the right send pipeline
        // without taking a destination parameter.
        if (granted) vm.startRecording(RecordTarget.Peer(peerId))
        else micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    val saveAttachment = rememberAttachmentSaver(vm)
    fullscreenImage?.let { msg ->
        // Closed when the photo is deleted meanwhile, by its sender for example.
        LaunchedEffect(msg.id) {
            vm.awaitDeleted(msg.id)
            fullscreenImage = null
        }
        ImageViewerDialog(
            base64 = msg.mediaBase64.orEmpty(),
            onSave = { saveAttachment(msg) },
            onDismiss = { fullscreenImage = null }
        )
    }

    VisibleConversation(peerId)
    // Typing events are collected by this screen's own ViewModel instance (each navigation
    // entry gets its own), so it has to subscribe itself.
    LaunchedEffect(Unit) { vm.startTypingListener() }
    LaunchedEffect(peerId) { vm.markRead(peerId) }
    // Also mark messages arriving while the screen is open, otherwise a conversation the user is
    // actively reading still accrues an unread badge (and withholds the read receipt) for later.
    // Mirrors GroupChatScreen.
    MarkReadWhileOpen(messages) { vm.markRead(peerId) }
    // Keyed on the newest message, not the list size: loading an older page grows the list at
    // the top, and following that as an "arrival" would yank the reader to the bottom.
    var previousNewestId by remember(peerId) { mutableStateOf<String?>(null) }
    LaunchedEffect(messages.lastOrNull()?.id) {
        if (messages.isEmpty()) return@LaunchedEffect
        // Follow only from the bottom: every message used to yank the list down, so reading
        // back through history was interrupted by any incoming message.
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
        vm.messagesBackTo(peerId, it)
    }

    if (showDeleteConversationDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteConversationDialog = false },
            icon = { Icon(Icons.Default.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.conv_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.conv_delete_message, peerName))

                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_delete_locally_sub)) },
                        modifier = Modifier.clickable {
                            vm.deleteConversation(peerId)
                            showDeleteConversationDialog = false
                            onNavigateBack()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_locally)) }

                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_delete_both_sub)) },
                        modifier = Modifier.clickable {
                            vm.deleteConversation(peerId)
                            vm.deleteConversationFromRemote(peerId)
                            showDeleteConversationDialog = false
                            onNavigateBack()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_both)) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showDeleteConversationDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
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
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                peerName.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        // Weighted like the circle title, so a long name ellipsizes instead of
                        // squeezing the options menu off the bar.
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                peerName,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            // Only for contacts whose location we receive (the same rule as the
                            // contact row's map pin): a send-only or messaging-only contact would
                            // otherwise read "No location yet" forever, or a stale "last seen"
                            // left over from before a role change.
                            val receivesLocation = when (peer?.locationRole) {
                                com.locapeer.data.entity.PeerEntity.ROLE_RECEIVE,
                                com.locapeer.data.entity.PeerEntity.ROLE_SEND_RECEIVE -> true
                                else -> false
                            }
                            val hb = lastHeartbeat
                            if (receivesLocation) {
                                Text(
                                    text = if (hb != null) {
                                        stringResource(
                                            R.string.contacts_last_seen,
                                            com.locapeer.util.DisplayFormat.relativeTimestamp(
                                                hb.timestamp, relativeTimeClock.value
                                            )
                                        )
                                    } else {
                                        stringResource(R.string.contacts_no_location_yet)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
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
                        IconButton(onClick = { showOptionsMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.chat_cd_options))
                        }
                        DropdownMenu(
                            expanded = showOptionsMenu,
                            onDismissRequest = { showOptionsMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(if (isArchived) stringResource(R.string.conv_unarchive) else stringResource(R.string.conv_archive)) },
                                leadingIcon = { Icon(if (isArchived) Icons.Default.Unarchive else Icons.Default.Archive, null) },
                                onClick = {
                                    showOptionsMenu = false
                                    vm.archiveConversation(peerId, !isArchived)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(if (isPeerMuted) stringResource(R.string.conv_unmute) else stringResource(R.string.conv_mute)) },
                                leadingIcon = { Icon(if (isPeerMuted) Icons.Default.Notifications else Icons.Default.NotificationsOff, null) },
                                onClick = {
                                    showOptionsMenu = false
                                    vm.setPeerMuted(peerId, !isPeerMuted)
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    showOptionsMenu = false
                                    showDeleteConversationDialog = true
                                }
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            Column {
                AnimatedVisibility(
                    visible = isPeerTyping,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Text(
                        stringResource(R.string.chat_typing, peerName),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                AnimatedVisibility(
                    visible = needsAppUpdate || weMustUpdate,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    // One release can't read the other, and nothing else says so: messages just
                    // never arrive. Either they need to update, or this app does.
                    Surface(color = MaterialTheme.colorScheme.errorContainer) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                stringResource(
                                    if (needsAppUpdate) R.string.chat_contact_needs_app_update
                                    else R.string.chat_update_app_to_reach_contact,
                                    peerName
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
                AnimatedVisibility(
                    visible = !messagingEnabled,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.Block,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                stringResource(R.string.chat_blocked_banner, peerName),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
                ChatInputBar(
                    value = inputText,
                    onValueChange = { newText ->
                        inputText = newText
                        textError = null
                        if (newText.isNotBlank() && composerContext !is ComposerContext.Edit) vm.onTyping(peerId)
                    },
                    onSend = {
                        if (!sendingText && inputText.isNotBlank()) {
                            val draft = inputText
                            val sentContext = composerContext
                            sendingText = true
                            val onResult: (TextSendResult) -> Unit = { result ->
                                // An edit never touched the unsent text.
                                val wasEdit = sentContext is ComposerContext.Edit
                                // Also when this screen is already gone: a sent message must not
                                // come back as unsent text.
                                if (result == TextSendResult.Sent && !wasEdit && vm.drafts.typedText(peerId) == draft) {
                                    vm.drafts.setTypedText(peerId, "")
                                }
                                if (inputText == draft) {
                                    if (result == TextSendResult.Sent) {
                                        // After an edit, bring the unsent text back.
                                        inputText = if (wasEdit) vm.drafts.typedText(peerId) else ""
                                        if (composerContext == sentContext) composerContext = null
                                    }
                                    textError = result.takeUnless { it == TextSendResult.Sent }
                                }
                                sendingText = false
                            }
                            when (sentContext) {
                                is ComposerContext.Edit -> vm.editMessage(sentContext.target, draft, onResult)
                                else -> vm.sendMessage(peerId, draft.trim(), sentContext?.target, onResult)
                            }
                        }
                    },
                    sendEnabled = !sendingText,
                    textError = textError,
                    composerContext = composerContext,
                    composerAuthor = composerContext?.target?.let(quoteAuthor).orEmpty(),
                    onCancelContext = {
                        if (composerContext is ComposerContext.Edit) inputText = vm.drafts.typedText(peerId)
                        composerContext = null
                        textError = null
                    },
                    onLocationShare = { vm.sendLocation(peerId) },
                    onAttachImage = attachments.pickPhoto,
                    onTakePhoto = attachments.takePhoto,
                    onAttachFile = attachments.pickFile,
                    isRecording = isRecording,
                    recordStartMs = vm.recordStartMs,
                    onStartRecording = onStartRecording,
                    onStopSendRecording = { vm.stopRecordingAndSend() },
                    onCancelRecording = { vm.cancelRecording() }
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
                SwipeToDeleteMessage(
                    msg = msg,
                    onDeleteLocal = { vm.deleteMessage(msg) },
                    onDeleteRemote = { vm.deleteMessageFromRemote(msg) },
                    onNavigateToMap = onNavigateToMap,
                    isPlaying = playingMessageId == msg.id,
                    onToggleAudio = { b64 -> vm.toggleAudioPlayback(msg.id, b64) },
                    onViewImage = { fullscreenImage = msg },
                    onOpenFile = { vm.openFile(msg) },
                    onSave = { saveAttachment(msg) },
                    onRetry = { vm.retryMessage(msg) },
                    bubbleColor = bubbleColor,
                    // Tapping the emoji that is already set clears the reaction.
                    onReact = { emoji ->
                        vm.setReaction(msg, if (msg.reaction == emoji) null else emoji)
                    },
                    // Only a message the contact also holds can be quoted or edited.
                    onReply = if (wireMessageId(msg).isNullOrBlank()) null
                        else { { startComposer(ComposerContext.Reply(msg)) } },
                    onEdit = if (!canEditMessage(msg, detectLocationPin(msg.content) != null)) null
                        else { { startComposer(ComposerContext.Edit(msg)) } },
                    quoted = rememberQuoted(vm, msg.replyToId),
                    quoteAuthor = quoteAuthor
                )
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun SwipeToDeleteMessage(
    msg: MessageEntity,
    onDeleteLocal: () -> Unit,
    onDeleteRemote: () -> Unit,
    onNavigateToMap: (Double, Double) -> Unit,
    isPlaying: Boolean = false,
    onToggleAudio: (String) -> Unit = {},
    onViewImage: (String) -> Unit = {},
    onOpenFile: () -> Unit = {},
    onSave: () -> Unit = {},
    onRetry: () -> Unit = {},
    bubbleColor: BubbleColor = BubbleColor.DEFAULT,
    onReact: (String) -> Unit = {},
    onReply: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
    quoted: List<MessageEntity>? = null,
    quoteAuthor: (MessageEntity) -> String = { "" }
) {
    val dismissState = rememberSwipeToDismissBoxState(
        positionalThreshold = { it * 0.4f }
    )
    var showDeleteDialog by remember { mutableStateOf(false) }
    // Long-press opens the reaction/actions sheet; the delete dialog is one of its actions.
    var showActions by remember { mutableStateOf(false) }

    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
            showDeleteDialog = true
            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }

    if (showDeleteDialog) {
        DeleteMessageDialog(
            msg = msg,
            onDeleteLocal = onDeleteLocal,
            onDeleteRemote = onDeleteRemote,
            onDismiss = { showDeleteDialog = false }
        )
    }

    if (showActions) {
        MessageActionsSheet(
            msg = msg,
            onReact = { emoji -> onReact(emoji); showActions = false },
            onSave = { showActions = false; onSave() },
            onDelete = { showActions = false; showDeleteDialog = true },
            onDismiss = { showActions = false },
            onReply = onReply?.let { reply -> { showActions = false; reply() } },
            onEdit = onEdit?.let { edit -> { showActions = false; edit() } }
        )
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(12.dp))
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.CenterEnd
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
        // `.fillMaxWidth()` makes the long-press hit area cover the whole row, and
        // `combinedClickable` lives OUTSIDE the SwipeToDismissBox's `pointerInput`
        // capture so long-press isn't intercepted by the swipe detector. Inner-content
        // taps (image / voice / location pin / delivery row) still route
        // through their own nested gesture modifiers on `MessageBubble`.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = {}, onLongClick = { showActions = true })
                .background(MaterialTheme.colorScheme.surface)
        ) {
            MessageBubble(
                msg,
                bubbleColor = bubbleColor,
                onNavigateToMap = onNavigateToMap,
                isPlaying = isPlaying,
                onToggleAudio = onToggleAudio,
                onViewImage = onViewImage,
                onOpenFile = onOpenFile,
                onRetry = onRetry,
                quoted = quoted,
                quoteAuthor = quoteAuthor
            )
        }
    }
}

/** Emoji offered in the long-press reaction bar. */
private val CHAT_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/**
 * Long-press menu for a message bubble: pick an emoji reaction or delete the message.
 * Shared with the circle chat, so the gesture behaves identically on both surfaces. The chosen
 * emoji is stored locally and published to the contact (or every circle member).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageActionsSheet(
    msg: MessageEntity,
    onReact: (String) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onReply: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null
) {
    val currentReaction = msg.reaction
    val context = LocalContext.current
    val copied = stringResource(R.string.chat_copied)
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        // Opens fully expanded, never half-way (the old skipPartiallyExpanded = true).
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 24.dp)) {
            Text(
                stringResource(R.string.chat_react_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CHAT_REACTIONS.forEach { emoji ->
                    val selected = emoji == currentReaction
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                            .clickable(
                                onClickLabel = stringResource(R.string.chat_react_with, emoji)
                            ) { onReact(emoji) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(emoji, fontSize = 22.sp)
                    }
                }
            }
            HorizontalDivider()
            if (currentReaction != null) {
                ListItem(
                    modifier = Modifier.clickable { onReact(currentReaction) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                ) { Text(stringResource(R.string.chat_remove_reaction)) }
            }
            if (onReply != null) {
                ListItem(
                    modifier = Modifier.clickable(onClick = onReply),
                    leadingContent = { Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                ) { Text(stringResource(R.string.chat_reply)) }
            }
            if (onEdit != null) {
                ListItem(
                    modifier = Modifier.clickable(onClick = onEdit),
                    leadingContent = { Icon(Icons.Default.Edit, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                ) { Text(stringResource(R.string.common_edit)) }
            }
            val words = if (msg.contentType == MessageType.TEXT) msg.content else msg.mediaCaption
            if (words != null) {
                ListItem(
                    modifier = Modifier.clickable { copyMessageText(context, words, copied); onDismiss() },
                    leadingContent = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                ) { Text(stringResource(R.string.chat_copy)) }
            }
            if (msg.contentType != MessageType.TEXT) {
                ListItem(
                    modifier = Modifier.clickable(onClick = onSave),
                    leadingContent = { Icon(Icons.Default.Download, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                ) { Text(stringResource(R.string.common_save)) }
            }
            ListItem(
                modifier = Modifier.clickable(onClick = onDelete),
                colors = ListItemDefaults.colors(containerColor = Color.Transparent)
            ) {
                Text(
                    stringResource(R.string.common_delete),
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/**
 * Delete options for one message: this device only, plus - for a message this device sent -
 * remove it from the contact or from both sides (NIP-09 remote deletion is sender-only).
 * Shared by the 1:1 and circle chats, which used to carry near-identical copies of this dialog
 * whose wording could drift apart.
 */
@Composable
internal fun DeleteMessageDialog(
    msg: MessageEntity,
    onDeleteLocal: () -> Unit,
    onDeleteRemote: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Delete, contentDescription = null) },
        title = { Text(stringResource(R.string.chat_delete_msg_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.chat_delete_msg_message))

                ListItem(
                    supportingContent = { Text(stringResource(R.string.conv_delete_locally_sub)) },
                    modifier = Modifier.clickable { onDeleteLocal(); onDismiss() },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                ) { Text(stringResource(R.string.conv_delete_locally)) }

                if (msg.isMine) {
                    // A circle message fans out to every member as their own encrypted copy, so its
                    // remote deletion reaches all of them - not one contact. Same two options as a
                    // 1:1 message, with circle wording instead of "from contact".
                    val inCircle = msg.groupId != null
                    ListItem(
                        supportingContent = {
                            Text(stringResource(
                                if (inCircle) R.string.chat_delete_from_members_sub
                                else R.string.chat_delete_from_contact_sub
                            ))
                        },
                        modifier = Modifier.clickable { onDeleteRemote(); onDismiss() },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) {
                        Text(stringResource(
                            if (inCircle) R.string.circles_delete_everywhere
                            else R.string.chat_delete_from_contact
                        ))
                    }
                    ListItem(
                        supportingContent = {
                            Text(stringResource(
                                if (inCircle) R.string.chat_delete_both_members_sub
                                else R.string.chat_delete_both_sub
                            ))
                        },
                        modifier = Modifier.clickable { onDeleteLocal(); onDeleteRemote(); onDismiss() },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) {
                        Text(stringResource(
                            if (inCircle) R.string.chat_delete_both_members
                            else R.string.conv_delete_both
                        ))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** Small emoji badge shown at the bottom of a bubble for a reaction. */
@Composable
internal fun ReactionChip(
    emoji: String,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onClick: (() -> Unit)? = null
) {
    val padding = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
    Surface(
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp
    ) {
        Text(
            emoji,
            style = MaterialTheme.typography.bodySmall,
            modifier = if (contentDescription != null) {
                padding.semantics { this.contentDescription = contentDescription }
            } else {
                padding
            }
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    msg: MessageEntity,
    bubbleColor: BubbleColor = BubbleColor.DEFAULT,
    onNavigateToMap: (Double, Double) -> Unit = { _, _ -> },
    isPlaying: Boolean = false,
    onToggleAudio: (String) -> Unit = {},
    onViewImage: (String) -> Unit = {},
    onOpenFile: () -> Unit = {},
    onRetry: () -> Unit = {},
    quoted: List<MessageEntity>? = null,
    quoteAuthor: (MessageEntity) -> String = { "" }
) {
    val alignment = if (msg.isMine) Alignment.End else Alignment.Start
    val bubbleBg = bubbleBackground(msg.isMine, bubbleColor)
    // Body, timestamp and delivery icons all share this colour so they stay readable on
    // every bubble background, including the user-picked custom colours.
    val contentColor = bubbleContent(msg.isMine, bubbleColor)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 280.dp)
                // Intentionally NO combinedClickable on the bubble Box. The SwipeToDismissBox
                // wrapper's `pointerInput` blocks nested combinedClickable long-press detection;
                // long-press on the message body is owned by the wrapper's outer Box (above
                // the swipe detector). Inner-content taps (image / voice / location pin) and
                // a tap on the delivery row (delivery status sheet) keep their own nested
                // gesture modifiers.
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
            Column {
                quoted?.let { QuotedMessage(it, quoteAuthor, contentColor) }
                when (msg.contentType) {
                    MessageType.IMAGE -> ImageMessageContent(
                        base64 = msg.mediaBase64,
                        onView = { msg.mediaBase64?.let(onViewImage) }
                    )
                    MessageType.AUDIO -> VoiceMessageContent(
                        base64 = msg.mediaBase64,
                        durationMs = msg.mediaDurationMs,
                        isPlaying = isPlaying,
                        contentColor = contentColor,
                        onToggle = { msg.mediaBase64?.let(onToggleAudio) }
                    )
                    MessageType.FILE -> FileMessageContent(
                        filename = msg.mediaFilename,
                        sizeBytes = msg.mediaBase64?.let { MediaUtils.approxDecodedSize(it) },
                        contentColor = contentColor,
                        onOpen = onOpenFile
                    )
                    else -> TextMessageContent(msg.content, contentColor, onNavigateToMap)
                }
                msg.mediaCaption?.let { TextMessageContent(it, contentColor, onNavigateToMap) }
                if (msg.isMine) {
                    var deliverySheetOpen by remember { mutableStateOf(false) }
                    // Plain `.clickable` (no long-press) so the parent SwipeToDeleteMessage
                    // wrapper's `onLongClick` still fires when the user long-presses on the
                    // delivery row of their own message - matching the circle chat's
                    // "long-press anywhere on the bubble = delete" behaviour. A regular tap
                    // here still opens the delivery-status sheet (cheaper gesture for "what
                    // does this icon mean?").
                    Row(
                        modifier = Modifier
                            .align(Alignment.End)
                            .clickable { deliverySheetOpen = true },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (msg.editedAt != null) EditedLabel(contentColor)
                        Text(
                            com.locapeer.util.DisplayFormat.timeOfDay(msg.timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor.copy(alpha = 0.75f)
                        )
                        MessageStatus(msg.deliveryState, contentColor)
                    }
                    if (deliverySheetOpen) {
                        DeliveryStatusSheet(msg.deliveryState, onRetry) { deliverySheetOpen = false }
                    }
                } else {
                    Row(
                        modifier = Modifier.align(Alignment.End),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (msg.editedAt != null) EditedLabel(contentColor)
                        Text(
                            com.locapeer.util.DisplayFormat.timeOfDay(msg.timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor.copy(alpha = 0.75f)
                        )
                    }
                }
                // Reactions at the bubble's bottom corner: the contact's, then this device's.
                if (msg.reaction != null || msg.peerReaction != null) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        msg.peerReaction?.let { emoji ->
                            ReactionChip(
                                emoji = emoji,
                                contentDescription = stringResource(R.string.chat_cd_reaction_from_contact)
                            )
                        }
                        msg.reaction?.let { emoji -> ReactionChip(emoji = emoji) }
                    }
                }
            }
        }
    }
}

/** The delivery icon of one of the user's own messages, in 1:1 and circle chats. */
@Composable
internal fun MessageStatus(deliveryState: String, contentColor: Color) {
    // The icon is tiny and the row is the only tap target, so the state has
    // to be announced: without a description a screen-reader user gets the
    // timestamp only and never learns whether the message was delivered.
    val (statusIcon, statusTint, statusLabel) = when (deliveryState) {
        DeliveryState.SENDING.name -> Triple(
            Icons.Default.AccessTime, contentColor.copy(alpha = 0.75f),
            R.string.chat_delivery_state_sending
        )
        DeliveryState.SENT.name -> Triple(
            Icons.Default.Done, contentColor.copy(alpha = 0.75f),
            R.string.chat_delivery_state_sent
        )
        DeliveryState.READ.name -> Triple(
            Icons.Default.DoneAll, contentColor,
            R.string.chat_delivery_state_read
        )
        DeliveryState.FAILED.name -> Triple(
            Icons.Default.Warning, contentColor,
            R.string.chat_delivery_state_failed
        )
        else -> // DELIVERED
            Triple(
                Icons.Default.DoneAll, contentColor.copy(alpha = 0.75f),
                R.string.chat_delivery_state_delivered
            )
    }
    // Not only an icon: the user has to notice that this one needs them.
    if (deliveryState == DeliveryState.FAILED.name) {
        Text(
            stringResource(R.string.chat_delivery_state_failed),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = contentColor
        )
    }
    Icon(
        statusIcon,
        contentDescription = stringResource(statusLabel),
        modifier = Modifier.size(12.dp),
        tint = statusTint
    )
}

/** The day the messages below it were sent, shown wherever the day changes. */
@Composable
internal fun DayHeading(timestamp: Long) {
    Text(
        DisplayFormat.dayHeading(timestamp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { heading() }
    )
}

/** Message text with tappable links, used in 1:1 and group chats. */
@Composable
internal fun LinkifiedText(
    text: String,
    style: androidx.compose.ui.text.TextStyle,
    onNavigateToMap: (Double, Double) -> Unit
) {
    // Long peer text is drawn as plain text: the URL scan below is a complex regular expression
    // run on the main thread for every bubble, and the receiver accepts up to 512 KiB per message.
    if (text.length > MAX_SCANNED_TEXT_CHARS) {
        Text(text = text, style = style)
        return
    }
    val context = LocalContext.current
    val noApp = stringResource(R.string.chat_link_no_app)
    // The annotated string is remembered across recompositions; read the latest callback at
    // click time rather than the one captured when the string was first built.
    val currentOnNavigateToMap by rememberUpdatedState(onNavigateToMap)
    val annotatedString = remember(text, style.color, noApp) {
        buildAnnotatedString {
            val matcher = Patterns.WEB_URL.matcher(text)
            var lastIndex = 0
            while (matcher.find()) {
                append(text.substring(lastIndex, matcher.start()))
                val url = text.substring(matcher.start(), matcher.end())

                val linkInteractionListener = { _: LinkAnnotation ->
                    val uri = withWebScheme(url).toUri()
                    val coordinates = mapCoordinatesOf(uri)
                    if (coordinates != null) {
                        currentOnNavigateToMap(coordinates.first, coordinates.second)
                    } else {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Exception) {
                            Toast.makeText(context, noApp, Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                val link = LinkAnnotation.Clickable(
                    tag = "URL",
                    styles = TextLinkStyles(
                        // Underlined in the bubble's own text colour: a fixed blue was unreadable
                        // on dark-theme and primary-coloured bubbles.
                        style = SpanStyle(
                            color = style.color,
                            textDecoration = TextDecoration.Underline
                        )
                    ),
                    linkInteractionListener = linkInteractionListener
                )

                withLink(link) {
                    append(url)
                }
                lastIndex = matcher.end()
            }
            append(text.substring(lastIndex))
        }
    }

    Text(
        text = annotatedString,
        style = style
    )
}

@Composable
internal fun ChatInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    onLocationShare: () -> Unit,
    onAttachImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onAttachFile: () -> Unit,
    isRecording: Boolean,
    recordStartMs: Long,
    onStartRecording: () -> Unit,
    onStopSendRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    sendEnabled: Boolean = true,
    textError: TextSendResult? = null,
    composerContext: ComposerContext? = null,
    composerAuthor: String = "",
    onCancelContext: () -> Unit = {}
) {
    // Editing replaces the text of an existing message, so attachments and voice notes are off.
    val editing = composerContext is ComposerContext.Edit
    Surface(shadowElevation = 4.dp) {
        Column {
            if (!isRecording && composerContext != null) {
                ComposerContextBar(composerContext, composerAuthor, onCancelContext)
            }
            if (isRecording) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onCancelRecording) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.chat_cd_cancel_recording),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error)
                        )
                        Text(stringResource(R.string.chat_recording), style = MaterialTheme.typography.bodyMedium)
                        RecordingTime(recordStartMs)
                    }
                    IconButton(onClick = onStopSendRecording) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(R.string.chat_cd_stop_send_recording),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!editing) {
                        IconButton(onClick = onLocationShare) {
                            Icon(
                                Icons.Default.MyLocation,
                                contentDescription = stringResource(R.string.chat_cd_share_location),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        AttachButton(onAttachImage, onTakePhoto, onAttachFile)
                    }
                    OutlinedTextField(
                        value = value,
                        onValueChange = onValueChange,
                        placeholder = { Text(stringResource(R.string.chat_input_placeholder)) },
                        modifier = Modifier.weight(1f),
                        maxLines = 4,
                        isError = textError != null
                    )
                    Spacer(Modifier.width(8.dp))
                    if (editing) {
                        IconButton(onClick = onSend, enabled = sendEnabled && value.isNotBlank()) {
                            Icon(Icons.Default.Check, contentDescription = stringResource(R.string.common_save))
                        }
                    } else if (value.isBlank()) {
                        IconButton(onClick = onStartRecording) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = stringResource(R.string.chat_cd_record_voice),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    } else {
                        IconButton(onClick = onSend, enabled = sendEnabled) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.chat_cd_send))
                        }
                    }
                }
            }
            if (!isRecording && textError != null) {
                Text(
                    text = stringResource(
                        if (textError == TextSendResult.TooLarge) R.string.chat_message_too_large
                        else R.string.chat_message_send_failed
                    ),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                )
            }
        }
    }
}

/** Opens a menu to attach a photo or a file, each with what happens to its size. */
@Composable
private fun AttachButton(onAttachImage: () -> Unit, onTakePhoto: () -> Unit, onAttachFile: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                Icons.Default.AttachFile,
                contentDescription = stringResource(R.string.chat_file_generic_name),
                tint = MaterialTheme.colorScheme.primary
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { AttachLabel(R.string.chat_cd_attach_image, R.string.chat_attach_photo_note) },
                leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                onClick = { expanded = false; onAttachImage() }
            )
            DropdownMenuItem(
                text = { AttachLabel(R.string.chat_take_photo, R.string.chat_attach_photo_note) },
                leadingIcon = { Icon(Icons.Default.PhotoCamera, contentDescription = null) },
                onClick = { expanded = false; onTakePhoto() }
            )
            DropdownMenuItem(
                text = {
                    AttachLabel(
                        R.string.chat_cd_attach_file,
                        R.string.chat_attach_file_limit,
                        R.string.chat_attach_file_photo_note
                    )
                },
                leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                onClick = { expanded = false; onAttachFile() }
            )
        }
    }
}

@Composable
private fun AttachLabel(@StringRes title: Int, @StringRes vararg notes: Int) {
    Column {
        Text(stringResource(title))
        notes.forEach { note ->
            Text(
                stringResource(note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Time recorded so far against the longest voice note, which stops and sends itself there. */
@Composable
private fun RecordingTime(startMs: Long) {
    val maxSeconds = MediaUtils.MAX_AUDIO_MS / 1000
    fun elapsedMs() = (SystemClock.elapsedRealtime() - startMs).coerceIn(0L, MediaUtils.MAX_AUDIO_MS)
    val seconds by produceState(elapsedMs() / 1000, startMs) {
        while (true) {
            val elapsed = elapsedMs()
            value = elapsed / 1000
            if (value >= maxSeconds) break
            delay(1000 - elapsed % 1000)
        }
    }
    Text(
        "${DateUtils.formatElapsedTime(seconds)} / ${DateUtils.formatElapsedTime(maxSeconds)}",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** Inline image thumbnail; tap to open the full-screen viewer. */
@Composable
internal fun ImageMessageContent(base64: String?, onView: () -> Unit) {
    // Decode off the main thread: a list of photo bubbles decoded synchronously during
    // composition dropped frames while scrolling. Cached thumbnails render immediately.
    val bitmap by produceState(initialValue = base64?.let { MediaUtils.cachedThumbnail(it) }, base64) {
        if (value == null && base64 != null) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                MediaUtils.decodeThumbnail(base64)
            }
        }
    }
    val image = bitmap
    if (image == null) {
        Text(stringResource(R.string.chat_preview_photo), style = MaterialTheme.typography.bodyMedium)
        return
    }
    Image(
        bitmap = image.asImageBitmap(),
        contentDescription = stringResource(R.string.chat_cd_view_image),
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .sizeIn(maxWidth = 240.dp, maxHeight = 320.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onView)
    )
}

/** Voice-note bubble: play/pause toggle plus duration. */
@Composable
internal fun VoiceMessageContent(
    base64: String?,
    durationMs: Long?,
    isPlaying: Boolean,
    contentColor: Color,
    onToggle: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.clickable(enabled = base64 != null, onClick = onToggle)
    ) {
        Icon(
            if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
            contentDescription = stringResource(
                if (isPlaying) R.string.chat_cd_pause_voice else R.string.chat_cd_play_voice
            ),
            tint = contentColor
        )
        Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(16.dp), tint = contentColor)
        Text(formatDuration(durationMs ?: 0L), style = MaterialTheme.typography.bodyMedium, color = contentColor)
    }
}

/** File-attachment chip: a document icon, the filename, and its size. Tap to open via the system
 *  viewer (handled by [MessagingViewModel.openFile]). */
@Composable
internal fun FileMessageContent(
    filename: String?,
    sizeBytes: Int?,
    contentColor: Color,
    onOpen: () -> Unit
) {
    val name = filename?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_file_generic_name)
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onOpen)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(contentColor.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = null, tint = contentColor)
        }
        Column(modifier = Modifier.widthIn(max = 200.dp)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            Text(
                if (sizeBytes != null) MediaUtils.formatSize(sizeBytes)
                else stringResource(R.string.chat_file_tap_to_open),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.7f)
            )
        }
    }
}

/** Full-screen image viewer shown when a photo message is tapped. */
@Composable
internal fun ImageViewerDialog(base64: String, onSave: () -> Unit, onDismiss: () -> Unit) {
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, base64) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            MediaUtils.decodeBase64ToBitmap(base64)
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f))
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            bitmap?.let { image ->
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(16.dp)
                )
            }
            Row(modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                IconButton(onClick = onSave) {
                    Icon(Icons.Default.Download, contentDescription = stringResource(R.string.common_save), tint = Color.White)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.chat_cd_close_image), tint = Color.White)
                }
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    // A peer-supplied duration is untrusted; clamp so the Int conversion cannot overflow.
    val totalSec = (ms.coerceIn(0L, MediaWire.MAX_DURATION_MS) / 1000).toInt()
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}


/**
 * Longest message body that is scanned for links and shared-location pins. Anything longer is
 * rendered verbatim, so the cost of the scan stays bounded whatever a contact sends.
 */
internal const val MAX_SCANNED_TEXT_CHARS = 8 * 1024

/** A shared location found in a message, and where its [link] stands in the text. */
internal data class LocationPin(val lat: Double, val lng: Double, val link: IntRange)

/**
 * Detects a shared-location message by finding the first OpenStreetMap URL carrying mlat/mlon
 * query params (the format [MessagingViewModel.sendLocation] / sendGroupLocation produce). Returns
 * the pin, or null for an ordinary text message. Rendering a card off this keeps the
 * pin backward-compatible: older clients still see a tappable link, newer ones see a card.
 */
internal fun detectLocationPin(content: String): LocationPin? {
    if (content.length > MAX_SCANNED_TEXT_CHARS) return null
    val matcher = Patterns.WEB_URL.matcher(content)
    while (matcher.find()) {
        val url = content.substring(matcher.start(), matcher.end())
        val uri = try { withWebScheme(url).toUri() } catch (_: Exception) { continue }
        mapCoordinatesOf(uri)?.let { (lat, lng) ->
            return LocationPin(lat, lng, matcher.start() until matcher.end())
        }
    }
    return null
}

/** The hosts whose `mlat`/`mlon` links count as a shared location. */
private val MAP_LINK_HOSTS = setOf("openstreetmap.org", "www.openstreetmap.org", "osm.org", "www.osm.org")

/**
 * The `mlat`/`mlon` pair of an OpenStreetMap link, or null when absent or not a real coordinate. Any
 * other site's link stays an ordinary link, which opens where it says it does. The text is
 * peer-controlled and `toDoubleOrNull` accepts "NaN", "Infinity" and out-of-range values, all of
 * which make MapLibre's `LatLng` throw - so tapping such a "location" would crash the map.
 */
private fun mapCoordinatesOf(uri: android.net.Uri): Pair<Double, Double>? {
    if (uri.host?.lowercase() !in MAP_LINK_HOSTS) return null
    val lat = uri.getQueryParameter("mlat")?.toDoubleOrNull() ?: return null
    val lng = uri.getQueryParameter("mlon")?.toDoubleOrNull() ?: return null
    return if (com.locapeer.util.GeoMath.isValidCoordinate(lat, lng)) lat to lng else null
}

/** [Patterns.WEB_URL] also matches bare domains ("example.com"), which no app can open without a
 *  scheme; give those https. Anything that already names a scheme is left as it is. */
private fun withWebScheme(url: String): String =
    if (url.contains("://")) url else "https://$url"

/** Compact tappable "shared location" card used for location-pin messages in 1:1 and group chats. */
@Composable
internal fun LocationPinCard(
    lat: Double,
    lng: Double,
    contentColor: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(contentColor.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Place,
                contentDescription = null,
                tint = contentColor
            )
        }
        Column {
            Text(
                stringResource(R.string.chat_shared_location),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor
            )
            Text(
                String.format(java.util.Locale.US, "%.5f, %.5f", lat, lng),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.7f)
            )
            Text(
                stringResource(R.string.chat_tap_to_open_map),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/**
 * Bottom-sheet shown on a tap on a sent message's delivery row. Surfaces the
 * state machine the small checkmark icon encodes so the user can confirm exactly
 * what "delivered" or "read" means (relay accepted vs. delivered vs. read receipt),
 * and so a "SENDING…" bubble that's been stuck gives a clear "failed / queued"
 * surface beyond the tiny clock icon. The sheet stays local to the bubble and
 * dismisses on a system drag or button tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeliveryStatusSheet(
    deliveryState: String,
    onRetry: () -> Unit,
    /** For a circle message: each member's name and the state of their copy. */
    members: List<Pair<String, String>> = emptyList(),
    onDismiss: () -> Unit
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        // Opens fully expanded, never half-way (the old skipPartiallyExpanded = true).
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(
                stringResource(R.string.chat_delivery_details_title),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(12.dp))
            if (members.isEmpty()) {
                DeliveryStateRow(deliveryState)
            } else {
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    members.forEach { (name, state) ->
                        Column {
                            Text(name, style = MaterialTheme.typography.labelLarge)
                            DeliveryStateRow(state)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            if (deliveryState == DeliveryState.FAILED.name) {
                OutlinedButton(
                    onClick = { onRetry(); onDismiss() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.common_try_again)) }
                Spacer(Modifier.height(8.dp))
            }
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.common_close))
            }
        }
    }
}

@Composable
private fun DeliveryStateRow(deliveryState: String) {
    val (icon, tint, body) = when (deliveryState) {
        DeliveryState.SENDING.name -> Triple(
            Icons.Default.AccessTime, MaterialTheme.colorScheme.onSurfaceVariant,
            stringResource(R.string.chat_delivery_state_sending)
        )
        DeliveryState.SENT.name -> Triple(
            Icons.Default.Done, MaterialTheme.colorScheme.onSurfaceVariant,
            stringResource(R.string.chat_delivery_state_sent)
        )
        DeliveryState.DELIVERED.name -> Triple(
            Icons.Default.DoneAll, MaterialTheme.colorScheme.onSurfaceVariant,
            stringResource(R.string.chat_delivery_state_delivered)
        )
        DeliveryState.READ.name -> Triple(
            Icons.Default.DoneAll, MaterialTheme.colorScheme.primary,
            stringResource(R.string.chat_delivery_state_read)
        )
        else -> Triple(
            Icons.Default.Warning, MaterialTheme.colorScheme.error,
            stringResource(R.string.chat_delivery_state_failed)
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, contentDescription = null, tint = tint)
        Text(body, style = MaterialTheme.typography.bodyMedium)
    }
}

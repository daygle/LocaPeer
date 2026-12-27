package com.locapeer.messaging

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.MarkChatUnread
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.*
import com.locapeer.map.PinStyle
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.ui.components.ContactAvatar
import com.locapeer.ui.components.ConversationShimmerRow
import com.locapeer.ui.components.EmptyState
import com.locapeer.ui.components.openRow
import com.locapeer.ui.components.openRowColors
import com.locapeer.util.badgeCount

private enum class LoadState { LOADING, EMPTY, CONTENT }

/** Sub-tabs of the Messages screen. Order is canonical and matches [SecondaryTabRow] layout.
 *  Stored as `Int` via the auto-assigned `ordinal` so the order here is also the runtime order. */
private enum class MessagesTab {
    CHATS,
    CIRCLES,
    ARCHIVED;

    companion object {
        fun fromOrdinal(i: Int): MessagesTab =
            entries.getOrNull(i) ?: CHATS
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationListScreen(
    onOpenChat: (peerId: String, peerName: String) -> Unit,
    onOpenGroup: (circleId: String) -> Unit = {},
    onCreateCircle: () -> Unit = {},
    onOpenMessage: (MessageHit) -> Unit = {},
    /** The chat or circle that is open beside this list. */
    openId: String? = null,
    vm: MessagingViewModel = hiltViewModel()
) {
    val conversations by vm.conversations.collectAsStateWithLifecycle()
    val archivedConversations by vm.archivedConversations.collectAsStateWithLifecycle()
    val groupConversations by vm.groupConversations.collectAsStateWithLifecycle()
    val archivedGroupConversations by vm.archivedGroupConversations.collectAsStateWithLifecycle()
    val peers by vm.peers.collectAsStateWithLifecycle()
    val pinStyles by vm.pinStyles.collectAsStateWithLifecycle()
    val unreadCounts by vm.unreadCounts.collectAsStateWithLifecycle()
    val chatsUnreadTotal by vm.chatsUnreadTotal.collectAsStateWithLifecycle()
    val circlesUnreadTotal by vm.circlesUnreadTotal.collectAsStateWithLifecycle()
    val searchQuery by vm.searchQuery.collectAsStateWithLifecycle()
    val sortOrder by vm.sortOrder.collectAsStateWithLifecycle()
    val mutedConversations by vm.mutedConversations.collectAsStateWithLifecycle()

    var showContactPicker by remember { mutableStateOf(false) }
    // rememberSaveable (not remember) so the selected sub-tab survives navigating into a chat or
    // circle and back: opening a circle chat disposes this screen's composition, and a plain
    // remember would reset the user to the Chats tab on return instead of the Circles tab.
    var selectedTab by rememberSaveable { mutableIntStateOf(MessagesTab.CHATS.ordinal) }
    // Kept with the query, so going back from a found message returns to the results.
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showBulkDeleteDialog by remember { mutableStateOf(false) }

    val currentTab = MessagesTab.fromOrdinal(selectedTab)
    val messageHits by vm.messageHits.collectAsStateWithLifecycle()
    fun hitsFor(tab: MessagesTab): List<MessageHit> = messageHits.filter { hit ->
        hit.section == when (tab) {
            MessagesTab.CHATS -> HitSection.CHATS
            MessagesTab.CIRCLES -> HitSection.CIRCLES
            MessagesTab.ARCHIVED -> HitSection.ARCHIVED
        }
    }
    val hasHits = hitsFor(currentTab).isNotEmpty()

    // Capture delegated properties to local vals to allow smart casting and ensure
    // consistency within this recomposition frame.
    val currentGroups = groupConversations
    val currentArchivedGroups = archivedGroupConversations

    // Switching tabs (not coming back to this screen) is treated as a "fresh context": drop any in-progress search and
    // selection mode, otherwise users would see a stale search bar / selection state
    // on a list that no longer matches. The query itself is shared screen state, so it is
    // cleared rather than carried across tabs (search and sort do apply to every tab).
    fun selectTab(tab: MessagesTab) {
        if (tab == currentTab) return
        selectedTab = tab.ordinal
        selectedIds = emptySet()
        showSearch = false
        vm.setSearchQuery("")
    }

    // Pre-compute content for the active non-Circles tab. The Circles tab is rendered
    // directly off the nullable `groupConversations` flow further below.
    val displayList: List<ConversationSummary>? = when (currentTab) {
        MessagesTab.CHATS -> conversations
        MessagesTab.ARCHIVED -> archivedConversations
        MessagesTab.CIRCLES -> null
    }

    val loadState = when (currentTab) {
        MessagesTab.CIRCLES -> when {
            currentGroups == null -> LoadState.LOADING
            currentGroups.isEmpty() && !hasHits -> LoadState.EMPTY
            else -> LoadState.CONTENT
        }
        MessagesTab.ARCHIVED -> when {
            displayList == null || currentArchivedGroups == null -> LoadState.LOADING
            displayList.isEmpty() && currentArchivedGroups.isEmpty() && !hasHits -> LoadState.EMPTY
            else -> LoadState.CONTENT
        }
        else -> when {
            displayList == null -> LoadState.LOADING
            displayList.isEmpty() && !hasHits -> LoadState.EMPTY
            else -> LoadState.CONTENT
        }
    }

    val safeList = displayList ?: emptyList()
    val safeGroups = currentGroups ?: emptyList()
    val safeArchivedGroups = currentArchivedGroups ?: emptyList()

    val isSelectionMode = selectedIds.isNotEmpty()
    BackHandler(enabled = isSelectionMode) { selectedIds = emptySet() }
    // Selection can hold peer device ids (Chats / Archived rows) and circle ids (Circles tab and
    // the circle section of the Archived tab). Bulk actions dispatch per id kind through this set;
    // selection is cleared on tab switch so the two id spaces never mix on the single-type tabs.
    val circleIdSet = (safeGroups.map { it.circle.id } + safeArchivedGroups.map { it.circle.id }).toSet()
    val selectedCircleIds = selectedIds.filter { it in circleIdSet }
    val selectedPeerIds = selectedIds.filterNot { it in circleIdSet }
    val allCurrentIds = when (currentTab) {
        MessagesTab.CHATS -> safeList.map { it.peer.deviceId }.toSet()
        MessagesTab.CIRCLES -> safeGroups.map { it.circle.id }.toSet()
        MessagesTab.ARCHIVED ->
            safeList.map { it.peer.deviceId }.toSet() + safeArchivedGroups.map { it.circle.id }
    }
    val allSelected = allCurrentIds.isNotEmpty() && selectedIds.containsAll(allCurrentIds)
    val archivingToArchive = currentTab != MessagesTab.ARCHIVED
    // When every selected conversation is already read, the bulk mark-read action would be a no-op,
    // so the button flips to "Mark unread" (re-flag) instead. A mixed selection keeps "Mark read".
    // Circle unread counts live on the group summaries rather than the per-peer map.
    val groupUnreadById = (safeGroups + safeArchivedGroups).associate { it.circle.id to it.unread }
    val selectedAllRead = selectedIds.isNotEmpty() &&
        selectedIds.all { (unreadCounts[it] ?: groupUnreadById[it] ?: 0) == 0 }

    if (showContactPicker) {
        ContactPickerDialog(
            peers = peers,
            pinStyles = pinStyles,
            onSelect = { peerId, peerName ->
                showContactPicker = false
                onOpenChat(peerId, peerName)
            },
            onDismiss = { showContactPicker = false }
        )
    }

    // Bulk delete is a 1:1-conversation action only. A circle is deleted from its own chat,
    // where the owner picks "Delete Locally" or "Delete for Everyone" (and a member leaves);
    // offering a third, silently local-only variant here would contradict those semantics and
    // the copy below. Circle rows stay selectable for mark read / archive, but never reach this
    // dialog, so its count and wording describe exactly what will happen.
    if (showBulkDeleteDialog) {
        val count = selectedPeerIds.size
        AlertDialog(
            onDismissRequest = { showBulkDeleteDialog = false },
            icon = { Icon(Icons.Default.Delete, contentDescription = null) },
            title = { Text(pluralStringResource(R.plurals.conv_delete_count, count, count)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_delete_locally_sub)) },
                        modifier = Modifier.clickable {
                            selectedPeerIds.forEach { vm.deleteConversation(it) }
                            showBulkDeleteDialog = false
                            selectedIds = emptySet()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_locally)) }
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_bulk_delete_both_sub)) },
                        modifier = Modifier.clickable {
                            selectedPeerIds.forEach {
                                vm.deleteConversation(it)
                                vm.deleteConversationFromRemote(it)
                            }
                            showBulkDeleteDialog = false
                            selectedIds = emptySet()
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_both)) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showBulkDeleteDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    navigationIcon = {
                        if (isSelectionMode) {
                            IconButton(onClick = { selectedIds = emptySet() }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.conv_cd_exit_selection))
                            }
                        }
                    },
                    title = {
                        if (isSelectionMode) {
                            Text(pluralStringResource(R.plurals.contacts_selected_count, selectedIds.size, selectedIds.size), fontWeight = FontWeight.SemiBold)
                        } else {
                            Text(stringResource(R.string.tab_messages), fontWeight = FontWeight.SemiBold)
                        }
                    },
                    colors = locaPeerTopAppBarColors(),
                    actions = {
                        if (isSelectionMode) {
                            IconButton(onClick = {
                                selectedIds = if (allSelected) emptySet() else allCurrentIds
                            }) {
                                Icon(
                                    if (allSelected) Icons.Default.CheckBox
                                    else Icons.Default.CheckBoxOutlineBlank,
                                    contentDescription = stringResource(R.string.conv_cd_select_all)
                                )
                            }
                        } else {
                            // Search + Sort are available on every list tab. Each tab's VM flow
                            // (conversations / groupConversations / archivedConversations +
                            // archivedGroupConversations) runs the same search/sort pipeline, so the
                            // controls apply on Chats, Circles and Archived alike.
                            IconButton(onClick = {
                                showSearch = !showSearch
                                if (!showSearch) vm.setSearchQuery("")
                            }) {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = stringResource(R.string.common_search),
                                    tint = if (showSearch) MaterialTheme.colorScheme.primary
                                           else LocalContentColor.current
                                )
                            }
                            Box {
                                IconButton(onClick = { showSortMenu = true }) {
                                    Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(R.string.common_sort))
                                }
                                DropdownMenu(
                                    expanded = showSortMenu,
                                    onDismissRequest = { showSortMenu = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.conv_sort_date)) },
                                        onClick = { vm.setSortOrder(SortOrder.DATE); showSortMenu = false },
                                        leadingIcon = { if (sortOrder == SortOrder.DATE) Icon(Icons.Default.Check, null) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.common_name)) },
                                        onClick = { vm.setSortOrder(SortOrder.NAME); showSortMenu = false },
                                        leadingIcon = { if (sortOrder == SortOrder.NAME) Icon(Icons.Default.Check, null) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.conv_sort_unread)) },
                                        onClick = { vm.setSortOrder(SortOrder.UNREAD); showSortMenu = false },
                                        leadingIcon = { if (sortOrder == SortOrder.UNREAD) Icon(Icons.Default.Check, null) }
                                    )
                                }
                            }
                            // Nothing to select on an empty/loading list: the button used to be
                            // shown anyway and did nothing when tapped.
                            if (allCurrentIds.isNotEmpty()) {
                                IconButton(onClick = { selectedIds = allCurrentIds }) {
                                    Icon(Icons.Default.CheckBoxOutlineBlank, contentDescription = stringResource(R.string.conv_cd_select_all))
                                }
                            }
                        }
                    }
                )
                AnimatedVisibility(
                    visible = showSearch && !isSelectionMode,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { vm.setSearchQuery(it) },
                        placeholder = { Text(stringResource(R.string.conv_search_placeholder)) },
                        singleLine = true,
                        leadingIcon = {
                            Icon(Icons.Default.Search, contentDescription = stringResource(R.string.common_search))
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { vm.setSearchQuery("") }) {
                                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close))
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                SecondaryTabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = currentTab == MessagesTab.CHATS,
                        onClick = { selectTab(MessagesTab.CHATS) },
                        text = { TabLabelWithBadge(stringResource(R.string.conv_tab_chats), chatsUnreadTotal) }
                    )
                    Tab(
                        selected = currentTab == MessagesTab.CIRCLES,
                        onClick = { selectTab(MessagesTab.CIRCLES) },
                        text = { TabLabelWithBadge(stringResource(R.string.conv_tab_circles), circlesUnreadTotal) }
                    )
                    Tab(
                        selected = currentTab == MessagesTab.ARCHIVED,
                        onClick = { selectTab(MessagesTab.ARCHIVED) },
                        text = { Text(stringResource(R.string.conv_tab_archived)) }
                    )
                }
            }
        },
        bottomBar = {
            if (isSelectionMode) {
                BottomAppBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Read/unread queries key on `peerId`, which for circle rows holds the
                        // circle id (the thread key), so mixed selections pass through unchanged.
                        if (selectedAllRead) {
                            BulkActionButton(
                                icon = { Icon(Icons.Default.MarkChatUnread, contentDescription = null) },
                                label = stringResource(R.string.conv_mark_unread),
                                onClick = {
                                    vm.markUnreadMultiple(selectedIds.toList())
                                    selectedIds = emptySet()
                                }
                            )
                        } else {
                            BulkActionButton(
                                icon = { Icon(Icons.Default.DoneAll, contentDescription = null) },
                                label = stringResource(R.string.conv_mark_read),
                                onClick = {
                                    vm.markReadMultiple(selectedIds.toList())
                                    selectedIds = emptySet()
                                }
                            )
                        }
                        BulkActionButton(
                            icon = {
                                Icon(
                                    if (archivingToArchive) Icons.Default.Archive else Icons.Default.Unarchive,
                                    contentDescription = null
                                )
                            },
                            label = if (archivingToArchive) stringResource(R.string.conv_archive) else stringResource(R.string.conv_unarchive),
                            onClick = {
                                selectedPeerIds.forEach { vm.archiveConversation(it, archivingToArchive) }
                                selectedCircleIds.forEach { vm.archiveCircle(it, archivingToArchive) }
                                selectedIds = emptySet()
                            }
                        )
                        // Only 1:1 conversations can be bulk-deleted - see the dialog below.
                        // A circles-only selection (the Circles tab always is) keeps mark read
                        // and archive, and deletes circles from their own chat instead.
                        if (selectedPeerIds.isNotEmpty()) {
                            BulkActionButton(
                                icon = { Icon(Icons.Default.Delete, contentDescription = null) },
                                label = stringResource(R.string.common_delete),
                                onClick = { showBulkDeleteDialog = true }
                            )
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            if (!isSelectionMode) {
                when (currentTab) {
                    MessagesTab.CHATS -> FloatingActionButton(onClick = { showContactPicker = true }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.conv_cd_new_message))
                    }
                    MessagesTab.CIRCLES -> FloatingActionButton(onClick = onCreateCircle) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.circles_new))
                    }
                    MessagesTab.ARCHIVED -> Unit /* no FAB on the Archive sub-tab */
                }
            }
        }
    ) { padding ->
        AnimatedContent(
            targetState = currentTab to loadState,
            transitionSpec = {
                fadeIn(tween(300)) togetherWith fadeOut(tween(200))
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            label = "conversations_state"
        ) { (tab, state) ->
            // Read the tab from the animation's own state, not the screen's current tab: the
            // outgoing content is still composed while it fades out and must keep drawing the
            // tab it belonged to.
            val tabList = when (tab) {
                MessagesTab.CHATS -> conversations.orEmpty()
                MessagesTab.ARCHIVED -> archivedConversations.orEmpty()
                MessagesTab.CIRCLES -> emptyList()
            }
            when (state) {
                LoadState.LOADING -> {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(5) { ConversationShimmerRow() }
                    }
                }
                LoadState.EMPTY -> {
                    when (tab) {
                        MessagesTab.CIRCLES -> {
                            val searching = searchQuery.isNotBlank()
                            EmptyState(
                                icon = Icons.Default.Group,
                                title = if (searching) stringResource(R.string.conv_empty_no_results, searchQuery)
                                    else stringResource(R.string.circles_empty_title),
                                subtitle = stringResource(
                                    if (searching) R.string.conv_empty_no_results_sub else R.string.circles_empty_body
                                )
                            )
                        }
                        else -> {
                            val emptyTitle = when {
                                searchQuery.isNotBlank() -> stringResource(R.string.conv_empty_no_results, searchQuery)
                                tab == MessagesTab.ARCHIVED -> stringResource(R.string.conv_empty_archived_title)
                                else -> stringResource(R.string.conv_empty_title)
                            }
                            val emptySubtitle = when {
                                searchQuery.isNotBlank() -> stringResource(R.string.conv_empty_no_results_sub)
                                tab == MessagesTab.ARCHIVED -> stringResource(R.string.conv_empty_archived_sub)
                                else -> stringResource(R.string.conv_empty_sub)
                            }
                            EmptyState(
                                icon = if (tab == MessagesTab.CHATS) Icons.Default.ChatBubbleOutline else Icons.Default.Archive,
                                title = emptyTitle,
                                subtitle = emptySubtitle
                            )
                        }
                    }
                }
                LoadState.CONTENT -> {
                    if (tab == MessagesTab.CIRCLES) {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(safeGroups, key = { it.circle.id }) { group ->
                                val isSelected = group.circle.id in selectedIds
                                SwipeActionsCircle(
                                    group = group,
                                    isSelected = isSelected,
                                    isSelectionMode = isSelectionMode,
                                    isOpen = group.circle.id == openId,
                                    isMuted = AppPreferences.circleMuteKey(group.circle.id) in mutedConversations,
                                    onClick = { onOpenGroup(group.circle.id) },
                                    onToggleSelect = {
                                        selectedIds = if (isSelected)
                                            selectedIds - group.circle.id
                                        else
                                            selectedIds + group.circle.id
                                    },
                                    onEnterSelectionMode = {
                                        selectedIds = setOf(group.circle.id)
                                    },
                                    onArchive = { vm.archiveCircle(group.circle.id, !group.circle.isArchived) }
                                )
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 72.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                            }
                            messageHitRows(hitsFor(tab), searchQuery.trim(), onOpenMessage)
                        }
                    } else {
                        // Chats: 1:1 rows. Archived: archived chats and circles as one list in the
                        // tab's sort order - they used to be two blocks, every chat above every
                        // circle, whatever the sort said. Remembered on its inputs: a selection
                        // tap recomposes this screen and must not re-sort every conversation.
                        val rows = remember(tab, tabList, safeArchivedGroups, sortOrder, unreadCounts) {
                            if (tab == MessagesTab.ARCHIVED) {
                                mergeConversationRows(tabList, safeArchivedGroups, sortOrder, unreadCounts)
                            } else {
                                tabList.map { ConversationRowItem.Chat(it) }
                            }
                        }
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(rows, key = { it.key }) { row ->
                                when (row) {
                                    is ConversationRowItem.Chat -> {
                                        val conv = row.summary
                                        val isSelected = conv.peer.deviceId in selectedIds
                                        SwipeActionsConversation(
                                            conv = conv,
                                            unreadCount = unreadCounts[conv.peer.deviceId] ?: 0,
                                            isSelected = isSelected,
                                            isSelectionMode = isSelectionMode,
                                            isOpen = conv.peer.deviceId == openId,
                                            isMuted = AppPreferences.peerMuteKey(conv.peer.deviceId) in mutedConversations,
                                            onClick = { onOpenChat(conv.peer.deviceId, conv.peer.displayName) },
                                            onToggleSelect = {
                                                selectedIds = if (isSelected)
                                                    selectedIds - conv.peer.deviceId
                                                else
                                                    selectedIds + conv.peer.deviceId
                                            },
                                            onEnterSelectionMode = {
                                                selectedIds = setOf(conv.peer.deviceId)
                                            },
                                            onDeleteLocal = { vm.deleteConversation(conv.peer.deviceId) },
                                            onDeleteRemote = { vm.deleteConversationFromRemote(conv.peer.deviceId) },
                                            onArchive = { vm.archiveConversation(conv.peer.deviceId, !conv.peer.isArchived) }
                                        )
                                    }
                                    is ConversationRowItem.Circle -> {
                                        val group = row.summary
                                        val isSelected = group.circle.id in selectedIds
                                        SwipeActionsCircle(
                                            group = group,
                                            isSelected = isSelected,
                                            isSelectionMode = isSelectionMode,
                                            isOpen = group.circle.id == openId,
                                            isMuted = AppPreferences.circleMuteKey(group.circle.id) in mutedConversations,
                                            onClick = { onOpenGroup(group.circle.id) },
                                            onToggleSelect = {
                                                selectedIds = if (isSelected)
                                                    selectedIds - group.circle.id
                                                else
                                                    selectedIds + group.circle.id
                                            },
                                            onEnterSelectionMode = {
                                                selectedIds = setOf(group.circle.id)
                                            },
                                            onArchive = { vm.archiveCircle(group.circle.id, !group.circle.isArchived) }
                                        )
                                    }
                                }
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 72.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                            }
                            messageHitRows(hitsFor(tab), searchQuery.trim(), onOpenMessage)
                        }
                    }
                }
            }
        }
    }
}

/** The messages a search found, below the conversations whose name matches. */
internal fun LazyListScope.messageHitRows(hits: List<MessageHit>, query: String, onOpen: (MessageHit) -> Unit) {
    if (hits.isEmpty()) return
    item(key = "message-hits") {
        Text(
            stringResource(R.string.tab_messages),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }
        )
    }
    items(hits, key = { "hit-" + it.message.id }) { hit ->
        val text = snippetAround(messageSnippet(hit.message), query)
        ListItem(
            supportingContent = {
                Text(
                    if (hit.message.isMine) stringResource(R.string.conv_preview_mine, text) else text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                Text(
                    com.locapeer.util.DisplayFormat.conversationTimestamp(hit.message.timestamp),
                    style = MaterialTheme.typography.labelSmall
                )
            },
            modifier = Modifier.clickable { onOpen(hit) }
        ) {
            Text(
                hit.conversationName.ifBlank { stringResource(R.string.fallback_unknown) },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** One row of a conversation list: a 1:1 chat or a circle, keyed for the LazyColumn. */
private sealed interface ConversationRowItem {
    val key: String

    data class Chat(val summary: ConversationSummary) : ConversationRowItem {
        override val key: String get() = summary.peer.deviceId
    }

    data class Circle(val summary: GroupConversationSummary) : ConversationRowItem {
        override val key: String get() = summary.circle.id
    }
}

/**
 * Archived chats and circles merged into one list, ordered with the same rules
 * [MessagingViewModel] applies to each list on its own (newest first, by name, or unread first).
 */
private fun mergeConversationRows(
    chats: List<ConversationSummary>,
    circles: List<GroupConversationSummary>,
    sort: SortOrder,
    unreadCounts: Map<String, Int>
): List<ConversationRowItem> {
    fun timestamp(row: ConversationRowItem): Long = when (row) {
        is ConversationRowItem.Chat -> row.summary.lastMessage.timestamp
        is ConversationRowItem.Circle -> row.summary.lastMessage?.timestamp ?: row.summary.circle.createdAt
    }
    fun name(row: ConversationRowItem): String = when (row) {
        is ConversationRowItem.Chat -> row.summary.peer.displayName
        is ConversationRowItem.Circle -> row.summary.circle.name
    }.lowercase(java.util.Locale.ROOT)
    fun hasUnread(row: ConversationRowItem): Boolean = when (row) {
        is ConversationRowItem.Chat -> (unreadCounts[row.summary.peer.deviceId] ?: 0) > 0
        is ConversationRowItem.Circle -> row.summary.unread > 0
    }
    val all = chats.map { ConversationRowItem.Chat(it) } + circles.map { ConversationRowItem.Circle(it) }
    return when (sort) {
        SortOrder.DATE -> all.sortedByDescending(::timestamp)
        SortOrder.NAME -> all.sortedBy(::name)
        SortOrder.UNREAD -> all.sortedWith(
            compareByDescending<ConversationRowItem> { hasUnread(it) }.thenByDescending(::timestamp)
        )
    }
}

/**
 * A sub-tab label with a trailing unread badge. Lets the Chats / Circles tabs surface unread that
 * lives on a tab the user isn't currently viewing, mirroring the per-row unread badges. The badge
 * is hidden at zero.
 */
@Composable
private fun TabLabelWithBadge(label: String, unread: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(label)
        if (unread > 0) {
            Badge(containerColor = MaterialTheme.colorScheme.primary) {
                Text(badgeCount(unread))
            }
        }
    }
}

@Composable
private fun BulkActionButton(
    icon: @Composable () -> Unit,
    label: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        IconButton(onClick = onClick) { icon() }
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

/** A circle row: a group icon with an unread badge, and the trailing "date-then-badge"
 *  idiom of `ConversationRow` (1:1 chats) so the Circles /
 *  Archived tabs surface the same last-message timestamp as the Chats tab. Long-press
 *  enters the same selection mode as chat rows (mark read / archive / delete via the
 *  bulk-action bar). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CircleRow(
    group: GroupConversationSummary,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
    isSelectionMode: Boolean = false,
    isOpen: Boolean = false,
    isMuted: Boolean = false,
    onClick: () -> Unit,
    onToggleSelect: () -> Unit = {},
    onEnterSelectionMode: () -> Unit = {}
) {
    val haptic = LocalHapticFeedback.current
    Surface(
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            supportingContent = {
                val preview = group.lastMessage?.let { messageSnippet(it) }
                Text(
                    preview ?: stringResource(R.string.circles_member_count, group.memberCount),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            leadingContent = {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.tertiaryContainer
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (isSelected) Icons.Default.Check else Icons.Default.Group,
                        contentDescription = null,
                        tint = if (isSelected) MaterialTheme.colorScheme.onPrimary
                               else MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            },
            trailingContent = {
                // Mirrors `ConversationRow`'s "date on top, badge below" idiom so rows in
                // the Circles / Archived tabs read their timestamp exactly like rows in the
                // Chats tab. When the circle has no messages yet, the supportingContent
                // already falls back to "X members" - the column just stays empty so the
                // row is visually balanced with chat rows that always carry a date.
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val lastTs = group.lastMessage?.timestamp
                    if (lastTs != null) {
                        Text(
                            com.locapeer.util.DisplayFormat.conversationTimestamp(lastTs),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (group.unread > 0) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (group.unread > 0) {
                        Badge(containerColor = MaterialTheme.colorScheme.primary) {
                            Text(badgeCount(group.unread))
                        }
                    }
                }
            },
            modifier = modifier.openRow(isOpen && !isSelectionMode).combinedClickable(
                onClick = { if (isSelectionMode) onToggleSelect() else onClick() },
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (isSelectionMode) onToggleSelect() else onEnterSelectionMode()
                }
            )
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(group.circle.name, fontWeight = FontWeight.Medium)
                if (isMuted) {
                    Icon(
                        Icons.Default.NotificationsOff,
                        contentDescription = stringResource(R.string.conv_cd_muted),
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** A circle's row. Deleting one affects its other members, so that is done from its own chat instead. */
@Composable
private fun SwipeActionsCircle(
    group: GroupConversationSummary,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    isOpen: Boolean,
    isMuted: Boolean,
    onClick: () -> Unit,
    onToggleSelect: () -> Unit,
    onEnterSelectionMode: () -> Unit,
    onArchive: () -> Unit
) {
    @Composable
    fun Content(modifier: Modifier) = CircleRow(
        group = group,
        isSelected = isSelected,
        isSelectionMode = isSelectionMode,
        isOpen = isOpen,
        isMuted = isMuted,
        onClick = onClick,
        onToggleSelect = onToggleSelect,
        onEnterSelectionMode = onEnterSelectionMode,
        modifier = modifier
    )
    // Swiping is off while selecting, as for chats.
    if (isSelectionMode) Content(Modifier)
    else SwipeableRow(isArchived = group.circle.isArchived, onArchive = onArchive) { actions ->
        Content(Modifier.semantics { customActions = actions })
    }
}

@Composable
private fun SwipeActionsConversation(
    conv: ConversationSummary,
    unreadCount: Int,
    isSelected: Boolean = false,
    isSelectionMode: Boolean = false,
    isOpen: Boolean = false,
    isMuted: Boolean = false,
    onClick: () -> Unit,
    onToggleSelect: () -> Unit = {},
    onEnterSelectionMode: () -> Unit = {},
    onDeleteLocal: () -> Unit,
    onDeleteRemote: () -> Unit,
    onArchive: () -> Unit
) {
    if (isSelectionMode) {
        Surface(
            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth()
        ) {
            ConversationRow(
                summary = conv,
                unreadCount = unreadCount,
                isSelected = isSelected,
                onClick = onToggleSelect,
                onLongClick = onToggleSelect
            )
        }
        return
    }

    var showDeleteDialog by remember { mutableStateOf(false) }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            icon = { Icon(Icons.Default.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.conv_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.conv_delete_message, conv.peer.displayName.ifBlank { stringResource(R.string.fallback_unknown) }))
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_delete_locally_sub)) },
                        modifier = Modifier.clickable { onDeleteLocal(); showDeleteDialog = false },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_locally)) }
                    ListItem(
                        supportingContent = { Text(stringResource(R.string.conv_delete_both_sub)) },
                        modifier = Modifier.clickable { onDeleteLocal(); onDeleteRemote(); showDeleteDialog = false },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    ) { Text(stringResource(R.string.conv_delete_both)) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    SwipeableRow(
        isArchived = conv.peer.isArchived,
        onArchive = onArchive,
        onDelete = { showDeleteDialog = true }
    ) { actions ->
        ConversationRow(
            summary = conv,
            unreadCount = unreadCount,
            isOpen = isOpen,
            isMuted = isMuted,
            onClick = onClick,
            onLongClick = onEnterSelectionMode,
            modifier = Modifier.semantics { customActions = actions }
        )
    }
}

/**
 * A chat or circle row: swiped towards the end it is archived, or unarchived if [isArchived];
 * towards the start it is deleted, where [onDelete] is given. [content] puts the same actions on
 * its clickable row, so screen readers offer them.
 */
@Composable
internal fun SwipeableRow(
    isArchived: Boolean,
    onArchive: () -> Unit,
    onDelete: (() -> Unit)? = null,
    content: @Composable (actions: List<CustomAccessibilityAction>) -> Unit
) {
    val dismissState = rememberSwipeToDismissBoxState(
        positionalThreshold = { it * 0.4f }
    )
    val archive by rememberUpdatedState(onArchive)
    val delete by rememberUpdatedState(onDelete)

    LaunchedEffect(dismissState.currentValue) {
        when (dismissState.currentValue) {
            SwipeToDismissBoxValue.EndToStart -> {
                delete?.invoke()
                dismissState.snapTo(SwipeToDismissBoxValue.Settled)
            }
            SwipeToDismissBoxValue.StartToEnd -> {
                archive()
                dismissState.snapTo(SwipeToDismissBoxValue.Settled)
            }
            else -> {}
        }
    }

    val archiveLabel = stringResource(if (isArchived) R.string.conv_unarchive else R.string.conv_archive)
    val deleteLabel = stringResource(R.string.common_delete)
    val actions = buildList {
        add(CustomAccessibilityAction(archiveLabel) { archive(); true })
        if (onDelete != null) add(CustomAccessibilityAction(deleteLabel) { delete?.invoke(); true })
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromEndToStart = onDelete != null,
        backgroundContent = {
            val direction = dismissState.dismissDirection
            val deleting = direction == SwipeToDismissBoxValue.EndToStart
            if (direction != SwipeToDismissBoxValue.Settled) Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        if (deleting) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.secondaryContainer
                    )
                    .padding(horizontal = 20.dp),
                contentAlignment = if (deleting) Alignment.CenterEnd else Alignment.CenterStart
            ) {
                Icon(
                    when {
                        deleting -> Icons.Default.Delete
                        isArchived -> Icons.Default.Unarchive
                        else -> Icons.Default.Archive
                    },
                    contentDescription = null,
                    tint = if (deleting) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }
    ) {
        Surface(color = MaterialTheme.colorScheme.surface) { content(actions) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    summary: ConversationSummary,
    unreadCount: Int,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
    isOpen: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    isMuted: Boolean = false
) {
    val hasUnread = unreadCount > 0
    val isBlocked = !summary.peer.messagingEnabled
    val haptic = LocalHapticFeedback.current
    ListItem(
        colors = openRowColors(isOpen),
        leadingContent = {
            Box(modifier = Modifier.size(48.dp)) {
                ContactAvatar(summary.peer.displayName, summary.pinStyle)
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        },
        supportingContent = {
            val preview = when {
                isBlocked -> stringResource(R.string.conv_messages_blocked)
                summary.lastMessage.isMine -> stringResource(R.string.conv_preview_mine, messageSnippet(summary.lastMessage))
                else -> messageSnippet(summary.lastMessage)
            }
            Text(
                preview,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (isBlocked) MaterialTheme.colorScheme.error
                        else if (hasUnread) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (hasUnread) FontWeight.Medium else FontWeight.Normal,
                style = if (isBlocked) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
            )
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    com.locapeer.util.DisplayFormat.conversationTimestamp(summary.lastMessage.timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (hasUnread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (hasUnread) {
                    Badge(containerColor = MaterialTheme.colorScheme.primary) { Text(badgeCount(unreadCount)) }
                }
            }
        },
        modifier = modifier.openRow(isOpen).combinedClickable(
            onClick = onClick,
            onLongClick = {
                // Same confirmation the circle rows give: entering selection mode is a mode
                // change, so acknowledge the long press instead of switching silently.
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onLongClick()
            }
        )
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                // A peer with no name keeps none in the row; never show an empty title.
                summary.peer.displayName.ifBlank { stringResource(R.string.fallback_unknown) },
                fontWeight = if (hasUnread) FontWeight.Bold else FontWeight.Normal
            )
            if (isBlocked) {
                Icon(
                    Icons.Default.Block,
                    contentDescription = stringResource(R.string.conv_messages_blocked),
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.error
                )
            }
            if (isMuted) {
                Icon(
                    Icons.Default.NotificationsOff,
                    contentDescription = stringResource(R.string.conv_cd_muted),
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ContactPickerDialog(
    peers: List<PeerEntity>,
    pinStyles: Map<String, PinStyle>,
    onSelect: (peerId: String, peerName: String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.conv_new_message_title)) },
        text = {
            if (peers.isEmpty()) {
                Text(
                    stringResource(R.string.conv_picker_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn {
                    items(peers, key = { it.deviceId }) { peer ->
                        ListItem(
                            leadingContent = {
                                ContactAvatar(
                                    peer.displayName, pinStyles[peer.deviceId], size = 40.dp,
                                    style = MaterialTheme.typography.titleSmall
                                )
                            },
                            modifier = Modifier.clickable { onSelect(peer.deviceId, peer.displayName) }
                        ) { Text(peer.displayName.ifBlank { stringResource(R.string.fallback_unknown) }) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

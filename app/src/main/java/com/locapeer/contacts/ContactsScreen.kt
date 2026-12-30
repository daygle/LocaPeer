package com.locapeer.contacts

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import com.locapeer.map.pinStyle
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.map.hasMapPin
import com.locapeer.ui.components.ContactAvatar
import com.locapeer.ui.components.EmptyState
import com.locapeer.ui.components.openRow
import com.locapeer.ui.components.openRowColors
import com.locapeer.ui.components.rememberRelativeTimeClock
import java.util.Locale

private enum class DataAction { DELETE_MESSAGES, DELETE_LOCATION, REMOVE_SELF, REMOVE_CONTACT }
private enum class SortOrder { LAST_SEEN, NAME }
private enum class BulkAction { REMOVE, DELETE_MESSAGES, DELETE_LOCATION }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(
    onNavigateToChat: (peerId: String, peerName: String) -> Unit,
    onNavigateToMap: (peerId: String) -> Unit = {},
    onNavigateToSharingSettings: (peerId: String, peerName: String) -> Unit = { _, _ -> },
    onNavigateToPendingRequests: () -> Unit = {},
    onNavigateToHistory: (peerId: String) -> Unit = {},
    onNavigateToInvite: () -> Unit = {},
    /** The contact whose settings are open beside this list. */
    openId: String? = null,
    onOpenContactRemoved: () -> Unit = {},
    vm: ContactsViewModel = hiltViewModel()
) {
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val pendingCount by vm.pendingRequestCount.collectAsStateWithLifecycle()

    // Their settings close with them. A contact that never was in the list is still loading.
    val openIsListed = openId != null && contacts.any { it.peer.deviceId == openId }
    var openWasListed by remember(openId) { mutableStateOf(false) }
    LaunchedEffect(openId, openIsListed) {
        if (openIsListed) openWasListed = true else if (openWasListed) onOpenContactRemoved()
    }

    // One-shot messages (e.g. a blocked supervisor removal) surfaced as a snackbar.
    // Strings are resolved via stringResource (Configuration-aware) here at composable
    // scope, not LocalContext.getString inside the effect - lint flags the latter for
    // returning stale values across configuration changes.
    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    // Held, not read, here: rows read it through the formatter, so each tick redraws only the
    // "last updated" labels.
    val relativeTimeClock = rememberRelativeTimeClock()
    val formatLastSeen: (Long) -> String = remember(vm) {
        { millis -> vm.formatLastSeen(millis, relativeTimeClock.value) }
    }
    val supervisorLockedMsg = stringResource(R.string.contacts_supervisor_locked)
    LaunchedEffect(Unit) {
        vm.messages.collect { resId ->
            val text = when (resId) {
                R.string.contacts_supervisor_locked -> supervisorLockedMsg
                else -> return@collect
            }
            snackbarHostState.showSnackbar(text)
        }
    }

    // Per-contact dialogs
    var confirmAction by remember { mutableStateOf<Pair<ContactItem, DataAction>?>(null) }
    var editingContact by remember { mutableStateOf<ContactItem?>(null) }
    var nameInput by remember { mutableStateOf("") }

    // Search / sort
    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var sortOrder by remember { mutableStateOf(SortOrder.NAME) }
    var showSortMenu by remember { mutableStateOf(false) }

    // Selection
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var pendingBulkAction by remember { mutableStateOf<BulkAction?>(null) }

    val isSelectionMode = selectedIds.isNotEmpty()
    val allIds = remember(contacts) { contacts.map { it.peer.deviceId }.toSet() }

    val displayList = remember(contacts, searchQuery, sortOrder) {
        val filtered = if (searchQuery.isBlank()) contacts
        else contacts.filter { it.peer.displayName.contains(searchQuery, ignoreCase = true) }
        when (sortOrder) {
            SortOrder.NAME -> filtered.sortedBy { it.peer.displayName.lowercase(Locale.ROOT) }
            // The row shows the age since this device received the update, not its sender timestamp.
            SortOrder.LAST_SEEN -> filtered.sortedByDescending { it.lastHeartbeat?.receivedAt ?: 0L }
        }
    }

    // "Select all" means every row on screen, not every stored contact: with a search active
    // the rest are hidden, and a bulk delete must never reach a contact the user cannot see.
    val visibleIds = remember(displayList) { displayList.map { it.peer.deviceId }.toSet() }
    val allSelected = ContactSelection.allVisibleSelected(selectedIds, visibleIds)

    // What a bulk action may touch. The selection can be older than the filter: select-all runs
    // unsearched, then a query narrows the list, and the search field stays editable while it
    // animates out of selection mode. Both the dialog count and the action use this set, so a
    // hidden contact cannot be removed.
    val actionableIds = remember(selectedIds, visibleIds) {
        ContactSelection.actionable(selectedIds, visibleIds)
    }

    // A contact can leave the list from elsewhere (they removed us, or our removal was blocked).
    // Drop such ids so the count and the bulk dialogs describe rows that are still there.
    LaunchedEffect(allIds) {
        if (!allIds.containsAll(selectedIds)) selectedIds = selectedIds.intersect(allIds)
    }

    BackHandler(enabled = isSelectionMode) { selectedIds = emptySet() }

    Scaffold(
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            // "Add contact" lives on the list itself (the familiar place for it) rather than only
            // as an icon in the top bar. Hidden during multi-select, where the bottom bar takes over.
            if (!isSelectionMode) {
                FloatingActionButton(
                    onClick = onNavigateToInvite,
                ) {
                    Icon(
                        Icons.Default.PersonAdd,
                        contentDescription = stringResource(R.string.contacts_add_contact)
                    )
                }
            }
        },
        topBar = {
            if (isSelectionMode) {
                TopAppBar(
                    colors = locaPeerTopAppBarColors(),
                    navigationIcon = {
                        IconButton(onClick = { selectedIds = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.contacts_cd_cancel_selection))
                        }
                    },
                    title = { Text(pluralStringResource(R.plurals.contacts_selected_count, actionableIds.size, actionableIds.size)) },
                    actions = {
                        IconButton(onClick = {
                            selectedIds = if (allSelected) emptySet() else visibleIds
                        }) {
                            Icon(
                                if (allSelected) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                                contentDescription = if (allSelected) stringResource(R.string.contacts_cd_deselect_all) else stringResource(R.string.contacts_cd_select_all)
                            )
                        }
                    }
                )
            } else {
                TopAppBar(
                    colors = locaPeerTopAppBarColors(),
                    title = { Text(stringResource(R.string.tab_contacts)) },
                    actions = {
                        IconButton(onClick = {
                            showSearch = !showSearch
                            if (!showSearch) searchQuery = ""
                        }) {
                            Icon(Icons.Default.Search, contentDescription = stringResource(R.string.common_search))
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
                                    text = { Text(stringResource(R.string.contacts_sort_last_seen)) },
                                    leadingIcon = { Icon(Icons.Default.AccessTime, null, Modifier.size(18.dp)) },
                                    trailingIcon = if (sortOrder == SortOrder.LAST_SEEN) {
                                        { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                                    } else null,
                                    onClick = { sortOrder = SortOrder.LAST_SEEN; showSortMenu = false }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.common_name)) },
                                    leadingIcon = { Icon(Icons.Default.SortByAlpha, null, Modifier.size(18.dp)) },
                                    trailingIcon = if (sortOrder == SortOrder.NAME) {
                                        { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                                    } else null,
                                    onClick = { sortOrder = SortOrder.NAME; showSortMenu = false }
                                )
                            }
                        }
                        IconButton(onClick = onNavigateToPendingRequests) {
                            BadgedBox(
                                badge = { if (pendingCount > 0) Badge { Text(com.locapeer.util.badgeCount(pendingCount)) } }
                            ) {
                                Icon(Icons.Default.Inbox, contentDescription = stringResource(R.string.contacts_cd_pending_requests))
                            }
                        }
                    }
                )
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
                        BulkActionButton(
                            icon = { Icon(Icons.Default.DeleteSweep, null) },
                            label = stringResource(R.string.contacts_bulk_delete_messages),
                            onClick = { pendingBulkAction = BulkAction.DELETE_MESSAGES }
                        )
                        BulkActionButton(
                            icon = { Icon(Icons.Default.LocationOff, null) },
                            label = stringResource(R.string.contacts_bulk_delete_locations),
                            onClick = { pendingBulkAction = BulkAction.DELETE_LOCATION }
                        )
                        BulkActionButton(
                            icon = { Icon(Icons.Default.Delete, null) },
                            label = stringResource(R.string.common_remove),
                            onClick = { pendingBulkAction = BulkAction.REMOVE }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            AnimatedVisibility(
                visible = showSearch && !isSelectionMode,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(stringResource(R.string.contacts_search_placeholder)) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                // The generic "Clear" verb; screen readers otherwise announce
                                // only "button".
                                Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.geo_polygon_clear))
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            if (contacts.isEmpty()) {
                EmptyState(
                    icon = Icons.Default.People,
                    title = stringResource(R.string.contacts_empty_title),
                    subtitle = stringResource(R.string.contacts_empty_subtitle),
                ) {
                    FilledTonalButton(onClick = onNavigateToInvite) {
                        Icon(Icons.Default.QrCode, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.contacts_scan_qr))
                    }
                }
            } else if (displayList.isEmpty()) {
                EmptyState(
                    icon = Icons.Default.Search,
                    title = stringResource(R.string.conv_empty_no_results, searchQuery),
                    subtitle = stringResource(R.string.conv_empty_no_results_sub)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    // Keep the last row clear of the "Add contact" FAB.
                    contentPadding = PaddingValues(bottom = 88.dp)
                ) {
                    items(displayList, key = { it.peer.deviceId }) { item ->
                        val isSelected = item.peer.deviceId in selectedIds
                        ContactRow(
                            item = item,
                            isSelected = isSelected,
                            isSelectionMode = isSelectionMode,
                            isOpen = item.peer.deviceId == openId,
                            formatLastSeen = formatLastSeen,
                            onMessage = { onNavigateToChat(item.peer.deviceId, item.peer.displayName) },
                            onShowOnMap = { onNavigateToMap(item.peer.deviceId) },
                            onShowHistory = { onNavigateToHistory(item.peer.deviceId) },
                            onRename = { nameInput = item.peer.displayName; editingContact = item },
                            onDeleteContact = { confirmAction = item to DataAction.REMOVE_CONTACT },
                            onRemoveSelf = { confirmAction = item to DataAction.REMOVE_SELF },
                            onDeleteMyMessages = { confirmAction = item to DataAction.DELETE_MESSAGES },
                            onDeleteMyLocation = { confirmAction = item to DataAction.DELETE_LOCATION },
                            onSharingSettings = {
                                onNavigateToSharingSettings(item.peer.deviceId, item.peer.displayName)
                            },
                            onToggleSelect = {
                                selectedIds = if (isSelected) selectedIds - item.peer.deviceId
                                else selectedIds + item.peer.deviceId
                            },
                            onEnterSelectionMode = { selectedIds = setOf(item.peer.deviceId) }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 72.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                    }
                }
            }
        }
    }

    // Bulk action confirmation dialogs
    pendingBulkAction?.let { action ->
        val count = actionableIds.size
        val (title, body, confirmLabel) = when (action) {
            BulkAction.REMOVE -> Triple(
                pluralStringResource(R.plurals.contacts_bulk_remove_title, count, count),
                pluralStringResource(R.plurals.contacts_bulk_remove_body, count, count),
                stringResource(R.string.common_remove)
            )
            BulkAction.DELETE_MESSAGES -> Triple(
                stringResource(R.string.contacts_delete_my_messages_title),
                pluralStringResource(R.plurals.contacts_bulk_delete_messages_body, count, count),
                stringResource(R.string.common_delete)
            )
            BulkAction.DELETE_LOCATION -> Triple(
                stringResource(R.string.contacts_delete_locations_title),
                pluralStringResource(R.plurals.contacts_bulk_delete_locations_body, count, count),
                stringResource(R.string.common_delete)
            )
        }
        AlertDialog(
            onDismissRequest = { pendingBulkAction = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(
                    // Nothing visible left to act on: the dialog would only remove zero rows.
                    enabled = actionableIds.isNotEmpty(),
                    onClick = {
                        val ids = actionableIds.toList()
                        when (action) {
                            BulkAction.REMOVE -> ids.forEach { vm.removePeer(it) }
                            BulkAction.DELETE_MESSAGES -> ids.forEach { vm.purgeMyMessagesOnPeer(it) }
                            BulkAction.DELETE_LOCATION -> ids.forEach { vm.purgeMyLocationOnPeer(it) }
                        }
                        selectedIds = emptySet()
                        pendingBulkAction = null
                    }
                ) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingBulkAction = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    // Per-contact rename dialog
    editingContact?.let { contact ->
        AlertDialog(
            onDismissRequest = { editingContact = null },
            title = { Text(stringResource(R.string.contacts_rename_title)) },
            text = {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text(stringResource(R.string.common_name)) },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { vm.renamePeer(contact.peer, nameInput); editingContact = null },
                    enabled = nameInput.isNotBlank()
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = { TextButton(onClick = { editingContact = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    // Per-contact destructive action dialog
    confirmAction?.let { (contact, action) ->
        val (title, body, confirmLabel) = when (action) {
            DataAction.REMOVE_CONTACT -> Triple(
                stringResource(R.string.contacts_remove_contact_title),
                stringResource(R.string.contacts_remove_contact_body, contact.peer.displayName),
                stringResource(R.string.common_remove)
            )
            DataAction.REMOVE_SELF -> Triple(
                stringResource(R.string.contacts_leave_title),
                stringResource(R.string.contacts_leave_body, contact.peer.displayName),
                stringResource(R.string.common_delete)
            )
            DataAction.DELETE_MESSAGES -> Triple(
                stringResource(R.string.contacts_delete_my_messages_title),
                stringResource(R.string.contacts_delete_my_messages_body, contact.peer.displayName),
                stringResource(R.string.common_delete)
            )
            DataAction.DELETE_LOCATION -> Triple(
                stringResource(R.string.contacts_delete_locations_title),
                stringResource(R.string.contacts_delete_locations_body, contact.peer.displayName),
                stringResource(R.string.common_delete)
            )
        }
        AlertDialog(
            onDismissRequest = { confirmAction = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(
                    onClick = {
                        when (action) {
                            DataAction.REMOVE_CONTACT -> vm.removePeer(contact.peer.deviceId)
                            DataAction.REMOVE_SELF -> vm.removeSelfFromPeer(contact.peer.deviceId)
                            DataAction.DELETE_MESSAGES -> vm.purgeMyMessagesOnPeer(contact.peer.deviceId)
                            DataAction.DELETE_LOCATION -> vm.purgeMyLocationOnPeer(contact.peer.deviceId)
                        }
                        confirmAction = null
                    }
                ) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmAction = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
}

@Composable
private fun BulkActionButton(
    icon: @Composable () -> Unit,
    label: String,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = onClick) { icon() }
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContactRow(
    item: ContactItem,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    isOpen: Boolean,
    formatLastSeen: (Long) -> String,
    onMessage: () -> Unit,
    onShowOnMap: () -> Unit,
    onShowHistory: () -> Unit,
    onRename: () -> Unit,
    onDeleteContact: () -> Unit,
    onRemoveSelf: () -> Unit,
    onDeleteMyMessages: () -> Unit,
    onDeleteMyLocation: () -> Unit,
    onSharingSettings: () -> Unit,
    onToggleSelect: () -> Unit,
    onEnterSelectionMode: () -> Unit
) {
    val hb = item.lastHeartbeat
    val canMessage = item.peer.messagingEnabled
    // The map's own rule: a stored last location can outlive a role change, since heartbeats are
    // never purged, and the menu item must not open the map where the contact has no pin.
    val canShowOnMap = hb != null && hasMapPin(item.peer, hb, System.currentTimeMillis())
    var showOverflow by remember { mutableStateOf(false) }

    ListItem(
        colors = openRowColors(isOpen),
        modifier = Modifier.openRow(isOpen).combinedClickable(
            onClick = if (isSelectionMode) onToggleSelect else onSharingSettings,
            onLongClick = if (isSelectionMode) null else onEnterSelectionMode
        ),
        leadingContent = {
            if (isSelected) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.onPrimary)
                }
            } else {
                ContactAvatar(item.peer.displayName, hb?.pinStyle)
            }
        },
        supportingContent = {
            // Show the age of the position, and say explicitly when the contact stopped
            // sharing on purpose: a paused pin that simply stops moving is otherwise
            // indistinguishable from an app that stopped receiving updates.
            val label = when (item.updateState) {
                ContactUpdateState.STOPPED_SHARING ->
                    if (hb != null) {
                        stringResource(R.string.contacts_last_updated_paused, formatLastSeen(hb.receivedAt))
                    } else {
                        stringResource(R.string.contacts_sharing_paused)
                    }
                ContactUpdateState.LAST_UPDATED ->
                    if (hb != null) {
                        stringResource(R.string.contacts_last_updated, formatLastSeen(hb.receivedAt))
                    } else {
                        stringResource(R.string.contacts_no_location_yet)
                    }
                ContactUpdateState.NO_UPDATE_YET -> stringResource(R.string.contacts_no_location_yet)
            }
            if (item.needsAppUpdate || item.mustUpdateApp) {
                // Nothing reaches a contact whose release can't read ours (or whose events ours
                // can't read), and no other sign says so.
                Text(
                    stringResource(
                        if (item.needsAppUpdate) R.string.contacts_needs_app_update
                        else R.string.contacts_update_app_to_reach
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            } else {
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        trailingContent = if (isSelectionMode) null else {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (canMessage) {
                        IconButton(onClick = onMessage) {
                            Icon(
                                Icons.AutoMirrored.Filled.Chat,
                                contentDescription = stringResource(R.string.cd_message),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { showOverflow = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.cd_more_options), modifier = Modifier.size(22.dp))
                        }
                        DropdownMenu(
                            expanded = showOverflow,
                            onDismissRequest = { showOverflow = false }
                        ) {
                            // Disabled until the contact has shared a location with us, so it never
                            // opens a map that has no pin for them.
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_cd_show_on_map)) },
                                leadingIcon = { Icon(Icons.Default.PinDrop, null, Modifier.size(18.dp)) },
                                enabled = canShowOnMap,
                                onClick = { showOverflow = false; onShowOnMap() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_view_sharing_settings)) },
                                leadingIcon = { Icon(Icons.Default.Settings, null, Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; onSharingSettings() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_view_location_history)) },
                                leadingIcon = { Icon(Icons.Default.History, null, Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; onShowHistory() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_rename_contact)) },
                                leadingIcon = { Icon(Icons.Default.Edit, null, Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; onRename() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.common_select)) },
                                leadingIcon = { Icon(Icons.Default.CheckBox, null, Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; onEnterSelectionMode() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_remove_contact_title), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Delete,
                                        null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                onClick = { showOverflow = false; onDeleteContact() }
                            )
                            HorizontalDivider()
                            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                Text(
                                    stringResource(R.string.contacts_on_contact_device),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_delete_my_messages_title)) },
                                leadingIcon = { Icon(Icons.Default.DeleteSweep, null, Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; onDeleteMyMessages() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_delete_locations_title)) },
                                leadingIcon = { Icon(Icons.Default.LocationOff, null, Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; onDeleteMyLocation() }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.contacts_leave_title), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.PersonRemove,
                                        null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                onClick = { showOverflow = false; onRemoveSelf() }
                            )
                        }
                    }
                }
            }
        }
    ) {
        Text(
            item.peer.displayName,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

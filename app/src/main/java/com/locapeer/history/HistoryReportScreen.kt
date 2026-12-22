package com.locapeer.history

import android.annotation.SuppressLint
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.toColorInt
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.map.LocaMap
import com.locapeer.map.LocaMapController
import com.locapeer.map.MapGeometry
import com.locapeer.map.MapLine
import com.locapeer.map.MapMarker
import com.locapeer.map.MarkerAnchor
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.RejectReason
import com.locapeer.map.MarkerIconFactory
import com.locapeer.ui.components.EmptyState
import com.locapeer.ui.components.MetresFilterSliderRow
import com.locapeer.ui.components.TimePickerDialog
import com.locapeer.util.DisplayFormat
import com.locapeer.util.motionLabelResource
import com.locapeer.util.normalizeHexColor
import org.maplibre.android.geometry.LatLng
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.SimpleTimeZone
import java.util.TimeZone

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryReportScreen(
    peerId: String? = null,
    isOwnHistoryMode: Boolean = false,
    onNavigateBack: (() -> Unit)? = null,
    vm: HistoryReportViewModel = hiltViewModel()
) {
    val selfPubkeyHex by vm.selfPubkeyHex.collectAsStateWithLifecycle()

    LaunchedEffect(peerId) {
        if (peerId != null) vm.selectPeer(peerId)
    }

    LaunchedEffect(isOwnHistoryMode, selfPubkeyHex) {
        val self = selfPubkeyHex
        if (isOwnHistoryMode && self != null) vm.selectPeer(self)
    }

    val broadcasters by vm.receiveContacts.collectAsStateWithLifecycle()
    val selectedPeerId by vm.selectedPeerId.collectAsStateWithLifecycle()
    val selectedDayStart by vm.selectedDayStart.collectAsStateWithLifecycle()
    val startMinute by vm.startMinute.collectAsStateWithLifecycle()
    val endMinute by vm.endMinute.collectAsStateWithLifecycle()
    val page by vm.page.collectAsStateWithLifecycle()
    val heartbeats = page.shown
    val recordedCount = page.recorded
    val filters by vm.filters.collectAsStateWithLifecycle()
    val addresses by vm.addresses.collectAsStateWithLifecycle()
    val selfDisplayName by vm.selfDisplayName.collectAsStateWithLifecycle()

    val isDark = isSystemInDarkTheme()

    val selectedPeer = broadcasters.find { it.deviceId == selectedPeerId }

    var showFilters by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showStartTimePicker by remember { mutableStateOf(false) }
    var showEndTimePicker by remember { mutableStateOf(false) }
    var peerDropdownExpanded by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) } // 0: Map, 1: List

    val dateFormat = remember { SimpleDateFormat("EEE d MMM yyyy", DisplayFormat.locale()) }
    val timeFormat = remember(DisplayFormat.use24HourTime) { DisplayFormat.timeFormat(withSeconds = true) }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = {
                    Text(
                        when {
                            selectedPeerId == selfPubkeyHex -> stringResource(R.string.settings_my_location_history)
                            selectedPeer != null -> stringResource(R.string.history_title_peer, selectedPeer.displayName)
                            else -> stringResource(R.string.peer_location_history)
                        }
                    )
                },
                navigationIcon = {
                    if (onNavigateBack != null) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { showFilters = true }) {
                        // The dot says points may be hidden, so a thinned trail isn't a mystery.
                        BadgedBox(badge = { if (filters.active) Badge() }) {
                            Icon(Icons.Default.FilterList, contentDescription = stringResource(R.string.history_filters))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                Spacer(Modifier.height(12.dp))

                if (broadcasters.isNotEmpty() || selfPubkeyHex != null) {
                    ExposedDropdownMenuBox(
                        expanded = peerDropdownExpanded,
                        onExpandedChange = { peerDropdownExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = when {
                                selectedPeerId == selfPubkeyHex -> selfDisplayName
                                selectedPeer != null -> selectedPeer.displayName
                                else -> stringResource(R.string.history_select_person)
                            },
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.history_person_label)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(peerDropdownExpanded) },
                            modifier = Modifier
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, true)
                                .fillMaxWidth()
                        )
                        ExposedDropdownMenu(
                            expanded = peerDropdownExpanded,
                            onDismissRequest = { peerDropdownExpanded = false }
                        ) {
                            selfPubkeyHex?.let { meId ->
                                DropdownMenuItem(
                                    text = { Text(selfDisplayName) },
                                    onClick = {
                                        vm.selectPeer(meId)
                                        peerDropdownExpanded = false
                                    }
                                )
                            }
                            broadcasters.forEach { peer ->
                                DropdownMenuItem(
                                    text = { Text(peer.displayName) },
                                    onClick = {
                                        vm.selectPeer(peer.deviceId)
                                        peerDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = { vm.prevDay() }) {
                                Icon(Icons.Default.ChevronLeft, contentDescription = stringResource(R.string.history_cd_prev_day))
                            }
                            TextButton(
                                onClick = { showDatePicker = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    dateFormat.format(Date(selectedDayStart)),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            IconButton(
                                onClick = { vm.nextDay() },
                                enabled = !vm.isToday()
                            ) {
                                Icon(Icons.Default.ChevronRight, contentDescription = stringResource(R.string.history_cd_next_day))
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.AccessTime, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    stringResource(R.string.history_time_filter),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { showStartTimePicker = true }) {
                                    Text(DisplayFormat.clockMinute(startMinute), style = MaterialTheme.typography.labelLarge)
                                }
                                Text("-", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(onClick = { showEndTimePicker = true }) {
                                    // The open end is the next midnight, which the picker shows as 23:59.
                                    Text(DisplayFormat.clockMinute(endMinute.coerceAtMost(MINUTES_PER_DAY - 1)), style = MaterialTheme.typography.labelLarge)
                                }
                            }

                            if (startMinute > 0 || endMinute < MINUTES_PER_DAY) {
                                IconButton(onClick = { vm.resetTimeRange() }, modifier = Modifier.size(32.dp)) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(R.string.history_cd_reset_time),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
            }

            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text(stringResource(R.string.tab_map)) }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text(stringResource(R.string.history_tab_list)) }
                )
            }

            when (selectedTab) {
                0 -> {
                    if (heartbeats.isEmpty()) {
                        HistoryEmptyState(recordedCount)
                    } else {
                        HistoryMapTab(
                            heartbeats = heartbeats,
                            addresses = addresses,
                            isDark = isDark,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                1 -> {
                    if (heartbeats.isEmpty()) {
                        HistoryEmptyState(recordedCount)
                    } else {
                        HistoryListTab(
                            heartbeats = heartbeats,
                            recordedCount = recordedCount,
                            addresses = addresses,
                            timeFormat = timeFormat,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 16.dp)
                        )
                    }
                }
            }
        }
    }

    if (showFilters) {
        AlertDialog(
            onDismissRequest = { showFilters = false },
            title = { Text(stringResource(R.string.history_filters)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    MetresFilterSliderRow(
                        title = stringResource(R.string.settings_min_distance_filtering),
                        subtitle = stringResource(R.string.settings_min_distance_filtering_subtitle),
                        valueMeters = filters.minDistanceMeters,
                        onCommit = vm::setMinDistanceMeters,
                        horizontalPadding = 0.dp
                    )
                    MetresFilterSliderRow(
                        title = stringResource(R.string.settings_hide_low_accuracy),
                        subtitle = stringResource(R.string.settings_hide_low_accuracy_subtitle),
                        valueMeters = filters.maxAccuracyMeters,
                        onCommit = vm::setMaxAccuracyMeters,
                        horizontalPadding = 0.dp
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showFilters = false }) { Text(stringResource(R.string.common_done)) } }
        )
    }

    if (showDatePicker) {
        HistoryDatePickerDialog(
            currentDayStart = selectedDayStart,
            onConfirm = { dayStartMs ->
                vm.selectDay(dayStartMs)
                showDatePicker = false
            },
            onDismiss = { showDatePicker = false }
        )
    }

    if (showStartTimePicker) {
        TimePickerDialog(
            initialMinute = startMinute,
            title = stringResource(R.string.history_start_time),
            onConfirm = { minutes ->
                vm.setStartMinute(minutes)
                showStartTimePicker = false
            },
            onDismiss = { showStartTimePicker = false }
        )
    }

    if (showEndTimePicker) {
        TimePickerDialog(
            initialMinute = endMinute.coerceAtMost(MINUTES_PER_DAY - 1),
            title = stringResource(R.string.history_end_time),
            onConfirm = { minutes ->
                vm.setEndMinute(minutes)
                showEndTimePicker = false
            },
            onDismiss = { showEndTimePicker = false }
        )
    }
}

/**
 * Shown when the window has no row to draw. A window whose readings were all hidden by a
 * display filter is not the same as one with nothing recorded: the stored count stays visible
 * and the accuracy filter is named, so a filtered day cannot read as an empty one.
 */
@Composable
private fun HistoryEmptyState(recordedCount: Int) {
    if (recordedCount > 0) {
        EmptyState(
            icon = Icons.Default.History,
            title = pluralStringResource(R.plurals.history_pings_recorded, recordedCount, recordedCount),
            // Existing string: it names the filter and says the readings are only hidden.
            subtitle = stringResource(R.string.settings_hide_low_accuracy_subtitle)
        )
    } else {
        // Nothing recorded for this window at all.
        EmptyState(
            icon = Icons.Default.History,
            title = stringResource(R.string.history_empty_title),
            subtitle = stringResource(R.string.history_empty_sub)
        )
    }
}

@Composable
private fun HistoryListTab(
    heartbeats: List<HeartbeatEntity>,
    recordedCount: Int,
    addresses: Map<Long, String>,
    timeFormat: SimpleDateFormat,
    modifier: Modifier = Modifier
) {
    if (heartbeats.isEmpty()) {
        EmptyState(
            icon = Icons.Default.History,
            title = stringResource(R.string.history_no_data_title),
            subtitle = stringResource(R.string.history_no_data_sub),
            modifier = modifier
        )
    } else {
        var selectedPing by remember { mutableStateOf<HeartbeatEntity?>(null) }
        ClearSelectionWhenGone(heartbeats, selectedPing) { selectedPing = null }

        Column(modifier = modifier) {
            Spacer(Modifier.height(8.dp))
            Text(
                // The stored count, not the visible rows: a display filter or a collapsed gap
                // must not change a statement about what was recorded.
                pluralStringResource(R.plurals.history_pings_recorded, recordedCount, recordedCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            // Runs of attempts with no position (location off, permission withdrawn) collapse
            // into one gap line, so a long outage explains itself without flooding the list.
            val newestFirst = remember(heartbeats) {
                HistoryListGrouping.group(heartbeats).asReversed()
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(newestFirst, key = { it.key }) { entry ->
                    when (entry) {
                        is HistoryListEntry.Reading -> HistoryPingCard(
                            ping = entry.ping,
                            address = addresses[entry.ping.id],
                            timeFormat = timeFormat,
                            onClick = { selectedPing = entry.ping }
                        )
                        is HistoryListEntry.Gap -> HistoryGapCard(entry, timeFormat)
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }

        selectedPing?.let { ping ->
            HistoryPingDetailDialog(
                ping = ping,
                address = addresses[ping.id],
                onDismiss = { selectedPing = null }
            )
        }
    }
}

/** One line standing in for a run of attempts that produced no position. */
@Composable
private fun HistoryGapCard(gap: HistoryListEntry.Gap, timeFormat: SimpleDateFormat) {
    val first = timeFormat.format(Date(gap.firstMs))
    val span = if (gap.count == 1) first else "$first – ${timeFormat.format(Date(gap.lastMs))}"
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            // Dimmed like other readings that were never shared.
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .alpha(0.6f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.LocationOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.history_gap_title, span),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    rejectReasonLabel(gap.reason) + " · " +
                        stringResource(R.string.history_gap_attempts, gap.count),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Drops a selected reading that is no longer in the shown list: another day was picked, a
 * display filter now hides it, or it was deleted (the contact's delete-my-location command,
 * retention). Otherwise its detail card would keep showing a location that is gone.
 */
@Composable
private fun ClearSelectionWhenGone(
    heartbeats: List<HeartbeatEntity>,
    selected: HeartbeatEntity?,
    clear: () -> Unit,
) {
    LaunchedEffect(heartbeats, selected?.id) {
        val id = selected?.id ?: return@LaunchedEffect
        if (heartbeats.none { it.id == id }) clear()
    }
}

// MapView is a library view we can't subclass to override performClick; the touch listener
// only toggles parent interception, returns false, and calls performClick on ACTION_UP.
@SuppressLint("ClickableViewAccessibility")
@Composable
private fun HistoryMapTab(
    heartbeats: List<HeartbeatEntity>,
    addresses: Map<Long, String>,
    isDark: Boolean,
    modifier: Modifier = Modifier
) {
    if (heartbeats.isEmpty()) {
        EmptyState(
            icon = Icons.Default.History,
            title = stringResource(R.string.history_no_data_title),
            subtitle = stringResource(R.string.history_no_data_sub),
            modifier = modifier
        )
        return
    }

    val context = LocalContext.current
    var map by remember { mutableStateOf<LocaMapController?>(null) }
    var selectedPing by remember { mutableStateOf<HeartbeatEntity?>(null) }
    ClearSelectionWhenGone(heartbeats, selectedPing) { selectedPing = null }
    val timestampFormat = remember(DisplayFormat.use24HourTime) {
        SimpleDateFormat("d MMM yyyy · ${DisplayFormat.timePattern(withSeconds = true)}", DisplayFormat.locale())
    }

    // Recenter the map on the tapped ping so its location is brought into view
    // (the bottom detail card covers the lower part of the map, so nudge the
    // target upward slightly to keep the pin clear of the card).
    LaunchedEffect(selectedPing, map) {
        val ping = selectedPing ?: return@LaunchedEffect
        val mv = map ?: return@LaunchedEffect
        val latOffset = mv.map.projection.visibleRegion.latLngBounds.latitudeSpan * 0.2
        // Recentring can shift a pole-side pin past the valid latitude range; clamp it.
        mv.animateTo((ping.lat - latOffset).coerceIn(-90.0, 90.0), ping.lng)
    }

    // A no_fix / permission_denied attempt has no position of its own - its coordinates are
    // only a placeholder for the row - so it stays in the list but never on the map.
    val mappedPings = remember(heartbeats) { heartbeats.filter { it.hasMappedPosition() } }
    val acceptedPings = remember(mappedPings) { mappedPings.filter { it.isAccepted } }
    val rejectedPings = remember(mappedPings) { mappedPings.filterNot { it.isAccepted } }

    // Only fit the viewport when the day's data changes - selecting a pin must not yank the
    // camera back out. A single fix has no bounds to fit, so it gets a useful neighbourhood view.
    LaunchedEffect(mappedPings, map) {
        val mv = map ?: return@LaunchedEffect
        if (mappedPings.isEmpty()) return@LaunchedEffect
        mv.fit(
            mappedPings.map { LatLng(it.lat, it.lng) },
            paddingPx = 64,
            animate = false,
            singlePointZoom = MapGeometry.fromLegacyZoom(14.0)
        )
    }

    val selectedId = selectedPing?.id
    val lines = remember(acceptedPings, rejectedPings) {
        // Stored rows can predate the current validation, so check before parsing.
        val pinColor = normalizeHexColor((acceptedPings.lastOrNull() ?: rejectedPings.lastOrNull())?.pinColor.orEmpty())
        val lineArgb = if (pinColor.isNotEmpty())
            pinColor.toColorInt().let {
                android.graphics.Color.argb(200, android.graphics.Color.red(it), android.graphics.Color.green(it), android.graphics.Color.blue(it))
            }
        else android.graphics.Color.argb(200, 66, 133, 244)
        buildList {
            // The solid breadcrumb is built from accepted readings only, so a coarse outlier
            // can never pull the drawn path off the trail the user actually shared.
            if (acceptedPings.size >= 2) {
                add(MapLine(acceptedPings.map { LatLng(it.lat, it.lng) }, lineArgb, widthDp = 3f))
            }
            // Rejected readings get no line of their own: they show as dimmed dots only.
        }
    }
    val markers = remember(mappedPings, selectedId) {
        val latestAcceptedId = acceptedPings.lastOrNull()?.id
        mappedPings.map { ping ->
            val isLatest = ping.id == latestAcceptedId
            val isRejected = !ping.isAccepted
            val isSelected = ping.id == selectedId
            val icon = if (isLatest) {
                MarkerIconFactory.create(
                    context = context,
                    displayName = ping.displayName,
                    isOverdue = false,
                    isSos = ping.isSos,
                    pinColor = ping.pinColor,
                    isSelected = isSelected
                )
            } else {
                MarkerIconFactory.createDotIcon(
                    context = context,
                    // Rejected points are dimmed grey: visible, but obviously not part of
                    // the trusted trail.
                    pinColor = if (isRejected) "#9E9E9E" else ping.pinColor,
                    isSos = ping.isSos,
                    isSelected = isSelected,
                    alpha = if (isRejected) 0.45f else 1f
                )
            }
            MapMarker(
                id = ping.id.toString(),
                lat = ping.lat,
                lng = ping.lng,
                icon = icon.bitmap,
                anchor = if (isLatest) MarkerAnchor.BOTTOM else MarkerAnchor.CENTER,
                zIndex = when {
                    isSelected -> 2f
                    isLatest -> 1f
                    isRejected -> 0f
                    else -> 0.5f
                }
            )
        }
    }

    Box(modifier = modifier.clipToBounds()) {
        LocaMap(
            modifier = Modifier.fillMaxSize(),
            isDark = isDark,
            markers = markers,
            lines = lines,
            onMarkerClick = { id -> selectedPing = heartbeats.firstOrNull { it.id.toString() == id } },
            onReady = { map = it },
            configureView = { view ->
                // The map sits inside a scrolling/paging screen: keep the parent from stealing
                // pan gestures while a finger is on the map.
                view.setOnTouchListener { v, event ->
                    when (event.action) {
                        android.view.MotionEvent.ACTION_DOWN,
                        android.view.MotionEvent.ACTION_MOVE ->
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            if (event.action == android.view.MotionEvent.ACTION_UP) {
                                v.performClick()
                            }
                        }
                    }
                    false
                }
            }
        )

        selectedPing?.let { ping ->
            Card(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(12.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (ping.isSos)
                        MaterialTheme.colorScheme.errorContainer
                    else
                        MaterialTheme.colorScheme.surface
                )
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (ping.isSos) {
                                Icon(Icons.Default.Warning, contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp))
                            }
                            Text(
                                timestampFormat.format(Date(ping.timestamp)),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        IconButton(onClick = { selectedPing = null }, modifier = Modifier.size(24.dp)) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.history_cd_dismiss), modifier = Modifier.size(16.dp))
                        }
                    }

                    addresses[ping.id]?.let { addr ->
                        Spacer(Modifier.height(4.dp))
                        Text(addr, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        "%.5f°, %.5f°".format(ping.lat, ping.lng),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.history_accuracy_label, DisplayFormat.distanceValue(ping.accuracy.toDouble())),
                            style = MaterialTheme.typography.labelSmall)
                        Text("🔋 ${ping.battery}%",
                            style = MaterialTheme.typography.labelSmall)
                        Text(speedLabel(ping.motionState, ping.speed, ping.bearing),
                            style = MaterialTheme.typography.labelSmall)
                        if (ping.altitude != 0.0) {
                            Text("⛰ ${DisplayFormat.elevationValue(ping.altitude)}",
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }

                    if (!ping.isAccepted) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = MaterialTheme.shapes.small
                            ) {
                                Text(
                                    stringResource(R.string.history_rejected),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            Text(
                                rejectReasonLabel(ping.parsedRejectReason),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                stringResource(R.string.history_fix_age_value, ping.fixAgeSeconds),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    MotionChip(ping.motionState)
                }
            }
        }
    }
}

@Composable
private fun HistoryPingCard(
    ping: HeartbeatEntity,
    address: String?,
    timeFormat: SimpleDateFormat,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (ping.isSos)
                MaterialTheme.colorScheme.errorContainer
            else
                MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            // Rejected readings are still listed, but visibly dimmed so they never read as
            // a shared position the contact actually received.
            modifier = Modifier
                .padding(12.dp)
                .alpha(if (ping.isAccepted) 1f else 0.6f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(64.dp)) {
                Text(
                    timeFormat.format(Date(ping.timestamp)),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (ping.isSos) MaterialTheme.colorScheme.onErrorContainer
                            else MaterialTheme.colorScheme.primary
                )
                if (ping.isSos) {
                    Spacer(Modifier.height(2.dp))
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = stringResource(R.string.map_sos),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            VerticalDivider(modifier = Modifier.height(56.dp))

            Column(modifier = Modifier.weight(1f)) {
                val hasPosition = ping.hasMappedPosition()
                if (!address.isNullOrBlank()) {
                    Text(
                        address,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2
                    )
                    if (hasPosition) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "%.5f°, %.5f°".format(ping.lat, ping.lng),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else if (hasPosition) {
                    Text(
                        "%.5f°, %.5f°".format(ping.lat, ping.lng),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                } else {
                    // No position was captured for this attempt - show why instead of a
                    // placeholder 0,0 that never existed.
                    Text(
                        rejectReasonLabel(ping.parsedRejectReason),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "±${DisplayFormat.distanceValue(ping.accuracy.toDouble())}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "🔋 ${ping.battery}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        speedLabel(ping.motionState, ping.speed, ping.bearing),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (ping.altitude != 0.0) {
                        Text(
                            "⛰ ${DisplayFormat.elevationValue(ping.altitude)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!ping.isAccepted) {
                        Text(
                            rejectReasonLabel(ping.parsedRejectReason),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                MotionChip(ping.motionState)
            }
        }
    }
}

@Composable
private fun HistoryPingDetailDialog(
    ping: HeartbeatEntity,
    address: String?,
    onDismiss: () -> Unit
) {
    val fullTimeFormat = remember(DisplayFormat.use24HourTime) {
        SimpleDateFormat("EEEE, d MMM yyyy", DisplayFormat.locale())
    }
    val clockFormat = remember(DisplayFormat.use24HourTime) {
        SimpleDateFormat(DisplayFormat.timePattern(withSeconds = true), DisplayFormat.locale())
    }
    val when0 = Date(ping.timestamp)

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        },
        icon = {
            Icon(
                if (ping.isSos) Icons.Default.Warning else Icons.Default.History,
                contentDescription = null,
                tint = if (ping.isSos) MaterialTheme.colorScheme.error
                       else MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    clockFormat.format(when0),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    fullTimeFormat.format(when0),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ping.isSos) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                stringResource(R.string.history_emergency_sos),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }

                if (!address.isNullOrBlank()) {
                    DetailRow(stringResource(R.string.history_detail_location), address)
                }
                if (ping.hasMappedPosition()) {
                    DetailRow(stringResource(R.string.history_detail_coordinates), "%.5f°, %.5f°".format(ping.lat, ping.lng))
                }
                DetailRow(stringResource(R.string.map_stat_accuracy), stringResource(R.string.history_within, DisplayFormat.distanceValue(ping.accuracy.toDouble())))
                DetailRow(stringResource(R.string.history_detail_movement), motionDescription(ping.motionState, ping.speed, ping.bearing, stringResource(R.string.history_movement_desc)))
                if (ping.altitude != 0.0) {
                    DetailRow(stringResource(R.string.map_stat_elevation), DisplayFormat.elevationValue(ping.altitude))
                }
                DetailRow(stringResource(R.string.map_stat_battery), "${ping.battery}%")
                // Which provider produced the fix: the first thing to check when a reading
                // was imprecise. Only this device's own readings record it.
                if (ping.source.isNotBlank()) {
                    DetailRow(stringResource(R.string.history_detail_source), sourceLabel(ping.source))
                }
                // When the provider actually took the fix, in the wearer's time zone at that
                // moment. Own readings only (the same rows that record a source): contacts'
                // readings carry neither a real capture time nor an offset.
                if (ping.source.isNotBlank() && ping.capturedAt > 0L) {
                    DetailRow(
                        stringResource(R.string.history_detail_fix_taken),
                        captureTimeLabel(ping.capturedAt, ping.capturedAtOffsetMinutes)
                    )
                }
                if (!ping.isAccepted) {
                    DetailRow(
                        stringResource(R.string.history_reject_reason),
                        rejectReasonLabel(ping.parsedRejectReason)
                    )
                    DetailRow(
                        stringResource(R.string.history_fix_age),
                        stringResource(R.string.history_fix_age_value, ping.fixAgeSeconds)
                    )
                }
            }
        }
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

/**
 * [capturedAtMs] as a clock time in the zone the device was in when the fix was taken. When
 * that differs from the current zone (the reading was taken while travelling) the stored UTC
 * offset is appended, so the time is never mistaken for local time here.
 */
private fun captureTimeLabel(capturedAtMs: Long, offsetMinutes: Int): String {
    val format = SimpleDateFormat(DisplayFormat.timePattern(withSeconds = true), DisplayFormat.locale())
    format.timeZone = SimpleTimeZone(offsetMinutes * 60_000, "capture")
    val time = format.format(Date(capturedAtMs))
    val currentOffsetMinutes = TimeZone.getDefault().getOffset(capturedAtMs) / 60_000
    if (currentOffsetMinutes == offsetMinutes) return time
    val sign = if (offsetMinutes < 0) "-" else "+"
    val abs = kotlin.math.abs(offsetMinutes)
    return "%s (UTC%s%02d:%02d)".format(Locale.ROOT, time, sign, abs / 60, abs % 60)
}

/** Readable name for a stored location provider; an unrecognised provider is shown as stored. */
@Composable
private fun sourceLabel(source: String): String = when (source.lowercase()) {
    "gps" -> "GPS"
    "network" -> stringResource(R.string.history_source_network)
    "fused" -> stringResource(R.string.history_source_fused)
    else -> source
}

/** Localized label for a stored reject-reason code; unknown/legacy values fall back to "Other". */
@Composable
private fun rejectReasonLabel(reason: RejectReason?): String = stringResource(
    when (reason) {
        RejectReason.TOO_IMPRECISE -> R.string.history_reject_too_imprecise
        RejectReason.STALE -> R.string.history_reject_stale
        RejectReason.NO_FIX -> R.string.history_reject_no_fix
        RejectReason.PERMISSION_DENIED -> R.string.history_reject_permission_denied
        RejectReason.OTHER, null -> R.string.history_reject_other
    }
)

/**
 * Full-sentence description of motion for the detail popup, e.g. "Driving 48 km/h heading NE".
 * [movingFormat] is a localized "%1$s %2$s heading %3$s" template (activity, speed, cardinal).
 */
@Composable
private fun motionDescription(motionState: String, speed: Float, bearing: Float, movingFormat: String): String {
    val activity = stringResource(motionLabelResource(motionState))
    return if (!motionState.equals("STATIONARY", ignoreCase = true) && speed > 0f) {
        String.format(DisplayFormat.locale(), movingFormat, activity, DisplayFormat.speedValue(speed), DisplayFormat.bearingToCardinal(bearing))
    } else {
        activity
    }
}

@Composable
private fun MotionChip(motionState: String) {
    val label = stringResource(motionLabelResource(motionState))
    val color = when (motionState.uppercase()) {
        "WALKING", "RUNNING" -> MaterialTheme.colorScheme.tertiaryContainer
        "DRIVING", "CYCLING" -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    Surface(color = color, shape = MaterialTheme.shapes.small) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryDatePickerDialog(
    currentDayStart: Long,
    onConfirm: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val initialUtcMs = localDayStartToUtcMidnight(currentDayStart)
    val datePickerState = rememberDatePickerState(
        initialSelectedDateMillis = initialUtcMs,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= initialUtcTodayMs()
        }
    )

    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                datePickerState.selectedDateMillis?.let { utcMs ->
                    onConfirm(utcMidnightToLocalDayStart(utcMs))
                } ?: onDismiss()
            }) { Text(stringResource(R.string.common_ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    ) {
        DatePicker(state = datePickerState)
    }
}

private fun localDayStartToUtcMidnight(localMs: Long): Long {
    val local = Calendar.getInstance().apply { timeInMillis = localMs }
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

private fun utcMidnightToLocalDayStart(utcMs: Long): Long {
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMs }
    return Calendar.getInstance().apply {
        set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

/**
 * Human-readable speed for a ping. Always returns a value so location history rows and
 * the pin popup have a speed field even when the person is still (shown as "0 km/h" /
 * "0 mph") rather than the field vanishing entirely. Units follow the user's setting.
 */
private fun speedLabel(motionState: String, speed: Float, bearing: Float): String {
    return if (!motionState.equals("STATIONARY", ignoreCase = true) && speed > 0f) {
        "${DisplayFormat.speedValue(speed)} · ${DisplayFormat.bearingToCardinal(bearing)}"
    } else {
        DisplayFormat.speedValue(0f)
    }
}

private fun initialUtcTodayMs(): Long {
    val today = Calendar.getInstance()
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        set(today.get(Calendar.YEAR), today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

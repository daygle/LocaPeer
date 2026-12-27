package com.locapeer.history

import android.annotation.SuppressLint
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DirectionsBike
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Commute
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import com.locapeer.map.pinStyle
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
    // Both keys are null while loading, which says nothing about whose history was opened.
    val showsSelf = if (selectedPeerId == null) isOwnHistoryMode else selectedPeerId == selfPubkeyHex

    var showFilters by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showStartTimePicker by remember { mutableStateOf(false) }
    var showEndTimePicker by remember { mutableStateOf(false) }
    var peerDropdownExpanded by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) } // 0: Map, 1: List
    // The reading "Show on map" was tapped for, so the map tab opens on it.
    var mapFocusId by remember { mutableStateOf<Long?>(null) }

    val dateLabel = remember(selectedDayStart) { shortDate(selectedDayStart) }
    // Seconds only matter when inspecting one reading, so they are left to its details.
    val timeFormat = remember(DisplayFormat.use24HourTime) { DisplayFormat.timeFormat() }
    val timeRangeActive = startMinute > 0 || endMinute < MINUTES_PER_DAY

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = {
                    Text(
                        when {
                            showsSelf -> stringResource(R.string.settings_my_location_history)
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
                        BadgedBox(badge = { if (filters.active || timeRangeActive) Badge() }) {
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
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (broadcasters.isNotEmpty() || selfPubkeyHex != null) {
                            TextButton(
                                onClick = { peerDropdownExpanded = true },
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) {
                                Text(
                                    when {
                                        showsSelf -> selfDisplayName
                                        selectedPeer != null -> selectedPeer.displayName
                                        else -> stringResource(R.string.history_select_person)
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Icon(
                                    Icons.Default.ArrowDropDown,
                                    contentDescription = stringResource(R.string.history_person_label)
                                )
                            }
                            DropdownMenu(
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
                    }
                    Row(modifier = Modifier.weight(1.2f), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { vm.prevDay() }) {
                            Icon(Icons.Default.ChevronLeft, contentDescription = stringResource(R.string.history_cd_prev_day))
                        }
                        TextButton(
                            onClick = { showDatePicker = true },
                            contentPadding = PaddingValues(0.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                dateLabel,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                                maxLines = 2
                            )
                        }
                        IconButton(
                            onClick = { vm.nextDay() },
                            enabled = !vm.isToday()
                        ) {
                            Icon(Icons.Default.ChevronRight, contentDescription = stringResource(R.string.history_cd_next_day))
                        }
                    }
                }

                // Only while a range is set, so a partial day never looks like the whole one.
                if (timeRangeActive) {
                    InputChip(
                        selected = true,
                        onClick = { showFilters = true },
                        label = { Text("${DisplayFormat.clockMinute(startMinute)} - ${rangeEndLabel(endMinute)}") },
                        leadingIcon = { Icon(Icons.Default.AccessTime, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        trailingIcon = {
                            IconButton(onClick = { vm.resetTimeRange() }, modifier = Modifier.size(24.dp)) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.history_cd_reset_time),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    )
                }
            }

            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = {
                        if (selectedTab != 0) mapFocusId = null
                        selectedTab = 0
                    },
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
                    } else if (heartbeats.none { it.hasMappedPosition() }) {
                        HistoryNothingToMap(heartbeats)
                    } else {
                        HistoryMapTab(
                            heartbeats = heartbeats,
                            addresses = addresses,
                            isDark = isDark,
                            focusId = mapFocusId,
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
                            timeline = page.timeline,
                            recordedCount = recordedCount,
                            addresses = addresses,
                            timeFormat = timeFormat,
                            onShowOnMap = { ping ->
                                mapFocusId = ping.id
                                selectedTab = 0
                            },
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
                    Text(stringResource(R.string.history_time_filter), style = MaterialTheme.typography.bodyLarge)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { showStartTimePicker = true }, contentPadding = PaddingValues(0.dp)) {
                            Text(DisplayFormat.clockMinute(startMinute))
                        }
                        Text("-", modifier = Modifier.padding(horizontal = 8.dp))
                        TextButton(onClick = { showEndTimePicker = true }, contentPadding = PaddingValues(0.dp)) {
                            Text(rangeEndLabel(endMinute))
                        }
                        Spacer(Modifier.weight(1f))
                        if (timeRangeActive) {
                            IconButton(onClick = { vm.resetTimeRange() }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.history_cd_reset_time))
                            }
                        }
                    }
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

/** The open end is the next midnight, which the picker shows as 23:59. */
private fun rangeEndLabel(endMinute: Int): String =
    DisplayFormat.clockMinute(endMinute.coerceAtMost(MINUTES_PER_DAY - 1))

/** The weekday for this year's days; an older day needs its year more. */
private fun shortDate(dayStartMs: Long): String {
    val year = Calendar.getInstance().apply { timeInMillis = dayStartMs }.get(Calendar.YEAR)
    val pattern = if (year == Calendar.getInstance().get(Calendar.YEAR)) "EEE d MMM" else "d MMM yyyy"
    return SimpleDateFormat(pattern, DisplayFormat.locale()).format(Date(dayStartMs))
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

/** Shown instead of an empty map when no reading of the window has a position, with the reasons. */
@Composable
private fun HistoryNothingToMap(heartbeats: List<HeartbeatEntity>) {
    val reasons = remember(heartbeats) { heartbeats.map { it.parsedRejectReason }.distinct() }
    EmptyState(
        icon = Icons.Default.History,
        title = pluralStringResource(R.plurals.history_pings_recorded, heartbeats.size, heartbeats.size),
        subtitle = reasons.map { rejectReasonLabel(it) }.distinct().joinToString(" · ")
    )
}

@Composable
private fun HistoryListTab(
    heartbeats: List<HeartbeatEntity>,
    timeline: List<HistoryListEntry>,
    recordedCount: Int,
    addresses: Map<Long, String>,
    timeFormat: SimpleDateFormat,
    onShowOnMap: (HeartbeatEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedPing by remember { mutableStateOf<HeartbeatEntity?>(null) }
    ClearSelectionWhenGone(heartbeats, selectedPing) { selectedPing = null }
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    val newestFirst = remember(timeline) { timeline.asReversed() }

    Column(modifier = modifier) {
        Spacer(Modifier.height(8.dp))
        Text(
            // The stored count, not the visible rows: a display filter or a collapsed row
            // must not change a statement about what was recorded.
            pluralStringResource(R.plurals.history_pings_recorded, recordedCount, recordedCount),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            newestFirst.forEach { entry ->
                when (entry) {
                    is HistoryListEntry.Reading -> item(key = "reading${entry.key}") {
                        HistoryPingCard(entry.ping, addresses[entry.ping.id], timeFormat, onClick = { selectedPing = entry.ping })
                    }
                    is HistoryListEntry.Gap -> item(key = "gap${entry.key}") { HistoryGapCard(entry, timeFormat) }
                    is HistoryListEntry.Span -> {
                        val key = (if (entry is HistoryListEntry.Stop) "stop" else "trip") + entry.key
                        val isExpanded = key in expanded
                        item(key = key) {
                            HistorySpanCard(
                                span = entry,
                                address = if (entry is HistoryListEntry.Stop) {
                                    entry.readings.firstNotNullOfOrNull { addresses[it.id] }
                                } else null,
                                timeFormat = timeFormat,
                                isExpanded = isExpanded,
                                onToggle = { expanded = if (isExpanded) expanded - key else expanded + key }
                            )
                        }
                        // Separate lazy items: a day of live updates can put thousands in one span.
                        if (isExpanded) {
                            items(entry.readings.asReversed(), key = { "reading${it.id}" }) { ping ->
                                HistoryPingCard(
                                    ping, addresses[ping.id], timeFormat,
                                    onClick = { selectedPing = ping },
                                    modifier = Modifier.padding(start = 24.dp)
                                )
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    selectedPing?.let { ping ->
        HistoryPingDetailDialog(
            ping = ping,
            address = addresses[ping.id],
            onShowOnMap = { onShowOnMap(ping) },
            onDismiss = { selectedPing = null }
        )
    }
}

/** One stop or trip; tapping it shows or hides the readings it was built from. */
@Composable
private fun HistorySpanCard(
    span: HistoryListEntry.Span,
    address: String?,
    timeFormat: SimpleDateFormat,
    isExpanded: Boolean,
    onToggle: () -> Unit
) {
    val motion = when (span) {
        is HistoryListEntry.Stop -> stringResource(R.string.motion_stationary)
        is HistoryListEntry.Trip ->
            span.motionState?.let { stringResource(motionLabelResource(it)) } ?: stringResource(R.string.history_moving)
    }
    val title = when (span) {
        is HistoryListEntry.Stop -> address ?: motion
        is HistoryListEntry.Trip -> "$motion · ~${DisplayFormat.distanceValue(span.distanceM)}"
    }
    val about = if (span is HistoryListEntry.Stop && span.isApproximate) "~" else ""
    val times = "$about${timeFormat.format(Date(span.startMs))} - $about${timeFormat.format(Date(span.endMs))}"
    val duration = DisplayFormat.humanizeRemaining((span.endMs - span.startMs) / 1000)
    val expandable = span.readings.isNotEmpty()

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (expandable) {
                        Modifier
                            .clickable(onClick = onToggle)
                            // Lets TalkBack announce the state in the user's language.
                            .semantics {
                                if (isExpanded) collapse { onToggle(); true } else expand { onToggle(); true }
                            }
                    } else Modifier
                )
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                when (span) {
                    is HistoryListEntry.Stop -> Icons.Default.Place
                    is HistoryListEntry.Trip -> when (span.motionState) {
                        "WALKING" -> Icons.AutoMirrored.Filled.DirectionsWalk
                        "RUNNING" -> Icons.AutoMirrored.Filled.DirectionsRun
                        "CYCLING" -> Icons.AutoMirrored.Filled.DirectionsBike
                        "DRIVING" -> Icons.Default.Commute
                        else -> Icons.Default.Timeline
                    }
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "$times · $duration",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expandable) {
                Icon(
                    if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** One line standing in for a run of attempts that produced no position. */
@Composable
private fun HistoryGapCard(gap: HistoryListEntry.Gap, timeFormat: SimpleDateFormat) {
    val first = timeFormat.format(Date(gap.firstMs))
    val span = if (gap.count == 1) first else "$first - ${timeFormat.format(Date(gap.lastMs))}"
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
    focusId: Long?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var map by remember { mutableStateOf<LocaMapController?>(null) }
    var selectedPing by remember { mutableStateOf(heartbeats.firstOrNull { it.id == focusId }) }
    // Opened from the list: the first camera move goes to that reading, not the whole day.
    var focusPending by remember { mutableStateOf(selectedPing != null) }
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
        if (focusPending) return@LaunchedEffect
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
        val focused = selectedPing.takeIf { focusPending }
        focusPending = false
        if (mappedPings.isEmpty()) return@LaunchedEffect
        mv.fit(
            (focused?.let { listOf(it) } ?: mappedPings).map { LatLng(it.lat, it.lng) },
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
                    pin = ping.pinStyle,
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
                        coordinatesText(ping.lat, ping.lng),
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
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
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
            Text(
                timeFormat.format(Date(ping.timestamp)),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (ping.isSos) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.primary
            )
            if (ping.isSos) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = stringResource(R.string.map_sos),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                val moving = !ping.motionState.equals("STATIONARY", ignoreCase = true) && ping.speed > 0f
                val motion = stringResource(motionLabelResource(ping.motionState)) +
                    if (moving) " · ${DisplayFormat.speedValue(ping.speed)}" else ""
                // Why it was never shared matters more than how the phone was moving.
                val summary = if (ping.isAccepted) motion else rejectReasonLabel(ping.parsedRejectReason)
                Text(
                    address?.takeIf { it.isNotBlank() } ?: summary,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!address.isNullOrBlank()) {
                    Text(
                        summary,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryPingDetailDialog(
    ping: HeartbeatEntity,
    address: String?,
    onShowOnMap: () -> Unit,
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
        dismissButton = if (ping.hasMappedPosition()) {
            { TextButton(onClick = onShowOnMap) { Text(stringResource(R.string.contacts_cd_show_on_map)) } }
        } else null,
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
                    DetailRow(stringResource(R.string.history_detail_coordinates), coordinatesText(ping.lat, ping.lng))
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
 * Full-sentence description of motion for the detail popup, e.g. "Vehicle 48 km/h heading NE".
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

/** Always with a decimal point: a decimal comma would run into the comma between the two. */
internal fun coordinatesText(lat: Double, lng: Double): String = "%.5f°, %.5f°".format(Locale.US, lat, lng)

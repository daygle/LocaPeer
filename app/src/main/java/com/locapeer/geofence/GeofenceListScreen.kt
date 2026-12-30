package com.locapeer.geofence

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Fence
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.supervised.supervisionAccessGranted
import com.locapeer.data.dao.AssignmentWithArea
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.sharing.toScheduleRules
import com.locapeer.ui.components.CardDivider
import com.locapeer.ui.components.EmptyState
import com.locapeer.ui.components.SettingsCard
import com.locapeer.ui.theme.GeofenceBoth
import com.locapeer.ui.theme.GeofenceEnter
import com.locapeer.ui.theme.GeofenceExit
import com.locapeer.util.GeofencePolygon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GeofenceListScreen(
    peerId: String? = null,
    initialAreaId: String? = null,
    onNavigateBack: () -> Unit,
    vm: GeofenceViewModel = hiltViewModel()
) {
    if (!supervisionAccessGranted(onNavigateBack)) return

    if (peerId == null) {
        GlobalGeofencesScreen(
            vm = vm,
            onNavigateBack = onNavigateBack,
            initialAreaId = initialAreaId
        )
    } else {
        ContactGeofencesScreen(peerId = peerId, vm = vm, onNavigateBack = onNavigateBack)
    }
}

/** Manage your own geofence areas (location + radius). Contacts are assigned separately and are never sent an area's position. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GlobalGeofencesScreen(
    vm: GeofenceViewModel,
    onNavigateBack: () -> Unit,
    initialAreaId: String? = null
) {
    val areas by vm.geofences.collectAsStateWithLifecycle()
    val assignments by vm.allAssignments.collectAsStateWithLifecycle()
    val announcements by vm.announcements.collectAsStateWithLifecycle()
    val contacts by vm.allContacts.collectAsStateWithLifecycle()
    val addressSearchEnabled by vm.addressSearchEnabled.collectAsStateWithLifecycle()

    var showCreateDialog by remember { mutableStateOf(false) }
    var editingArea by remember { mutableStateOf<GeofenceEntity?>(null) }
    var tellingArea by remember { mutableStateOf<GeofenceEntity?>(null) }
    var pendingDelete by remember { mutableStateOf<GeofenceEntity?>(null) }
    val deleteAreaFailed by vm.deleteAreaFailed.collectAsStateWithLifecycle()
    // A map tap on a fence label navigates here with that area id; open its editor once
    // the areas have loaded, and never re-open it after the user dismisses the dialog.
    var consumedInitialAreaId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(areas, initialAreaId) {
        val id = initialAreaId ?: return@LaunchedEffect
        if (id == consumedInitialAreaId) return@LaunchedEffect
        areas.firstOrNull { it.id == id }?.let {
            editingArea = it
            consumedInitialAreaId = id
        }
    }

    // Without the nameless, so they fall back to "Unknown" instead of leaving a gap in a list.
    val nameByDevice = contacts.filter { it.displayName.isNotBlank() }.associate { it.deviceId to it.displayName }
    val announcementsByFence = announcements.groupBy { it.geofenceId }
    val assignmentsByFence = assignments.groupBy { it.geofenceId }

    // Import/export. Both formats are plain text, so the picker accepts any file and the
    // parser decides by content - a GeoJSON file named .txt (or vice versa) still works.
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exchangeMessage by remember { mutableStateOf<ExchangeMessage?>(null) }
    var exportMenuOpen by remember { mutableStateOf(false) }

    // Bounded read: an oversized file is refused rather than loaded whole into memory.
    fun readText(uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
            // Read in small chunks up to the same cap. The old version allocated the full
            // 2,000,001-char array (~4 MB) for every import, however small the file.
            val sb = StringBuilder()
            val buffer = CharArray(8 * 1024)
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                sb.appendRange(buffer, 0, n)
                if (sb.length > MAX_IMPORT_FILE_CHARS) return@use null
            }
            sb.toString()
        }
    }.getOrNull()

    // [payload] is a lambda so the serialising happens on the IO thread too: writing every
    // stored polygon into one string is real work and must not run on the main thread.
    fun writeText(uri: Uri, payload: () -> String) {
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    // "wt" also shortens an existing file the user chose to replace.
                    context.contentResolver.openOutputStream(uri, "wt")
                        ?.bufferedWriter()?.use { it.write(payload()) } != null
                }.getOrDefault(false)
            }
            if (!written) exchangeMessage = ExchangeMessage.FileError
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                // Reading AND parsing stay off the main thread: the parser validates each
                // ring with an O(n^2) check, so a large file must not freeze the screen.
                val imported = withContext(Dispatchers.IO) {
                    val fileName = displayName(context, uri)
                    val text = readText(uri) ?: return@withContext null
                    runCatching { GeofenceExchange.parse(text, fileName) }.getOrNull()
                }
                when {
                    imported == null -> exchangeMessage = ExchangeMessage.FileError
                    imported.areas.isEmpty() -> exchangeMessage = ExchangeMessage.NoAreas
                    else -> vm.importAreas(imported.areas) { added ->
                        exchangeMessage = if (added == null) ExchangeMessage.FileError
                        else ExchangeMessage.Imported(added, skipped = imported.skipped + imported.areas.size - added)
                    }
                }
            }
        }
    }

    val exportGeoJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/geo+json")
    ) { uri -> if (uri != null) writeText(uri) { GeofenceExchange.exportGeoJson(areas) } }

    val exportKmlLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.google-earth.kml+xml")
    ) { uri -> if (uri != null) writeText(uri) { GeofenceExchange.exportKml(areas) } }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(stringResource(R.string.settings_geofences)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
                actions = {
                    IconButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                        Icon(
                            Icons.Default.FileUpload,
                            contentDescription = stringResource(R.string.geo_import)
                        )
                    }
                    Box {
                        IconButton(onClick = { exportMenuOpen = true }) {
                            Icon(
                                Icons.Default.FileDownload,
                                contentDescription = stringResource(R.string.geo_export)
                            )
                        }
                        DropdownMenu(
                            expanded = exportMenuOpen,
                            onDismissRequest = { exportMenuOpen = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.geo_export_geojson)) },
                                onClick = {
                                    exportMenuOpen = false
                                    exportGeoJsonLauncher.launch("locapeer-geofences.json")
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.geo_export_kml)) },
                                onClick = {
                                    exportMenuOpen = false
                                    exportKmlLauncher.launch("locapeer-geofences.kml")
                                }
                            )
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreateDialog = true }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.geo_cd_add_area))
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp)
        ) {
            if (areas.isEmpty()) {
                item {
                    EmptyState(
                        icon = Icons.Default.Fence,
                        title = stringResource(R.string.geo_empty_title),
                        subtitle = stringResource(R.string.geo_empty_sub) + "\n\n" +
                            stringResource(R.string.geo_areas_private),
                        modifier = Modifier.fillParentMaxSize()
                    )
                }
            } else {
                item {
                    val unknownName = stringResource(R.string.geo_unknown)
                    SettingsCard(
                        headerIcon = Icons.Default.Fence,
                        headerTitle = stringResource(R.string.geo_section_areas)
                    ) {
                        Text(
                            stringResource(R.string.geo_areas_private),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp)
                        )
                        areas.forEachIndexed { index, area ->
                            val names = assignmentsByFence[area.id].orEmpty()
                                .map { nameByDevice[it.trackedDeviceId] ?: unknownName }
                                .distinct()
                            val toldNames = announcementsByFence[area.id].orEmpty()
                                .map { nameByDevice[it.recipientDeviceId] ?: unknownName }
                            GeofenceAreaRow(
                                area = area,
                                assignedNames = names,
                                toldNames = toldNames,
                                onEdit = { editingArea = area },
                                onTellOthers = { tellingArea = area },
                                onDelete = { pendingDelete = area }
                            )
                            if (index < areas.lastIndex) {
                                CardDivider()
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog || editingArea != null) {
        GeofenceAreaDialog(
            existing = editingArea,
            addressSearchEnabled = addressSearchEnabled,
            onDismiss = { showCreateDialog = false; editingArea = null },
            onSave = { name, lat, lng, radius, polygon, color ->
                val current = editingArea
                if (current != null) {
                    vm.updateArea(
                        current.copy(
                            name = name, lat = lat, lng = lng, radiusMetres = radius, polygon = polygon, color = color.id
                        )
                    )
                } else {
                    vm.createArea(name, lat, lng, radius, polygon, color)
                }
                showCreateDialog = false
                editingArea = null
            }
        )
    }

    tellingArea?.let { area ->
        AnnouncementDialog(
            area = area,
            existing = announcementsByFence[area.id].orEmpty(),
            contacts = contacts,
            onDismiss = { tellingArea = null },
            onSave = { recipients, triggerOn, scheduleRules ->
                vm.setAnnouncements(area.id, recipients, triggerOn, scheduleRules)
                tellingArea = null
            }
        )
    }

    exchangeMessage?.let { message ->
        val text = when (message) {
            ExchangeMessage.FileError -> stringResource(R.string.geo_file_failed)
            ExchangeMessage.NoAreas -> stringResource(R.string.geo_import_empty)
            is ExchangeMessage.Imported -> {
                val done = stringResource(R.string.geo_import_done, message.count)
                if (message.skipped == 0) done
                else done + "\n" + stringResource(R.string.geo_import_skipped, message.skipped)
            }
        }
        AlertDialog(
            onDismissRequest = { exchangeMessage = null },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { exchangeMessage = null }) {
                    Text(stringResource(R.string.common_ok))
                }
            }
        )
    }

    if (deleteAreaFailed) {
        AlertDialog(
            onDismissRequest = vm::dismissDeleteAreaError,
            title = { Text(stringResource(R.string.geo_delete_failed)) },
            confirmButton = {
                TextButton(onClick = vm::dismissDeleteAreaError) {
                    Text(stringResource(R.string.common_ok))
                }
            }
        )
    }

    pendingDelete?.let { area ->
        val count = (
            assignmentsByFence[area.id].orEmpty().map { it.trackedDeviceId } +
                announcementsByFence[area.id].orEmpty().map { it.recipientDeviceId }
            ).distinct().size
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.geo_delete_title)) },
            text = {
                Text(
                    if (count > 0)
                        pluralStringResource(R.plurals.geo_delete_assigned, count, area.name, count)
                    else
                        stringResource(R.string.geo_delete_simple, area.name)
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.deleteArea(area); pendingDelete = null }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
}

/** Assign shared geofence areas to a single contact, each with its own enter/exit trigger. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContactGeofencesScreen(
    peerId: String,
    vm: GeofenceViewModel,
    onNavigateBack: () -> Unit
) {
    val areas by vm.geofences.collectAsStateWithLifecycle()
    val contacts by vm.receiveContacts.collectAsStateWithLifecycle()
    val assignments by remember(peerId) { vm.assignmentsForContact(peerId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())

    val contactName = contacts.find { it.deviceId == peerId }?.displayName?.takeIf { it.isNotBlank() }
    val title = if (contactName != null) stringResource(R.string.geo_for_contact, contactName) else stringResource(R.string.settings_geofences)

    var showAssignDialog by remember { mutableStateOf(false) }
    var editingAssignment by remember { mutableStateOf<AssignmentWithArea?>(null) }
    var pendingDelete by remember { mutableStateOf<AssignmentWithArea?>(null) }
    var showNoAreas by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { if (areas.isEmpty()) showNoAreas = true else showAssignDialog = true }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.geo_cd_assign))
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp)
        ) {
            if (assignments.isEmpty()) {
                item {
                    EmptyState(
                        icon = Icons.Default.Fence,
                        title = stringResource(R.string.geo_empty_contact_title),
                        subtitle = stringResource(R.string.geo_empty_contact_sub),
                        modifier = Modifier.fillParentMaxSize()
                    )
                }
            } else {
                item {
                    SettingsCard(
                        headerIcon = Icons.Default.Fence,
                        headerTitle = stringResource(R.string.geo_section_assignments)
                    ) {
                        assignments.forEachIndexed { index, assignment ->
                            AssignmentRow(
                                assignment = assignment,
                                onToggle = { vm.setAssignmentActive(assignment.assignmentId, it) },
                                onEdit = { editingAssignment = assignment },
                                onDelete = { pendingDelete = assignment }
                            )
                            if (index < assignments.lastIndex) {
                                CardDivider()
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { assignment ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.geo_delete_title)) },
            text = { Text(stringResource(R.string.geo_delete_simple, assignment.name)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.removeAssignment(assignment.assignmentId)
                    pendingDelete = null
                }) { Text(stringResource(R.string.common_remove)) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    if (showAssignDialog || editingAssignment != null) {
        AssignmentDialog(
            existing = editingAssignment,
            areas = areas,
            takenAreaIds = assignments.mapTo(HashSet()) { it.geofenceId } - setOfNotNull(editingAssignment?.geofenceId),
            onDismiss = { showAssignDialog = false; editingAssignment = null },
            onSave = { geofenceId, trigger, scheduleRules, reportAtStart ->
                val current = editingAssignment
                if (current != null) {
                    vm.updateAssignment(current, peerId, geofenceId, trigger, scheduleRules, reportAtStart)
                } else {
                    vm.addAssignment(geofenceId, peerId, trigger, scheduleRules, reportAtStart)
                }
                showAssignDialog = false
                editingAssignment = null
            }
        )
    }

    if (showNoAreas) {
        AlertDialog(
            onDismissRequest = { showNoAreas = false },
            title = { Text(stringResource(R.string.geo_no_areas_title)) },
            text = { Text(stringResource(R.string.geo_no_areas_msg)) },
            confirmButton = { TextButton(onClick = { showNoAreas = false }) { Text(stringResource(R.string.common_ok)) } }
        )
    }
}

@Composable
private fun GeofenceAreaRow(
    area: GeofenceEntity,
    assignedNames: List<String>,
    toldNames: List<String>,
    onEdit: () -> Unit,
    onTellOthers: () -> Unit,
    onDelete: () -> Unit
) {
    ListItem(
        modifier = Modifier.clickable(onClick = onEdit),
        leadingContent = {
            // White on a disc of the area's colour shows on the light and the dark theme.
            Box(
                modifier = Modifier.size(36.dp).background(GeofenceColor.fromId(area.color).color, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Fence, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
            }
        },
        supportingContent = {
            val ring = remember(area.polygon) { GeofencePolygon.decode(area.polygon) }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (ring != null) stringResource(R.string.geo_polygon_summary, ring.size)
                    else stringResource(R.string.geo_radius_label, com.locapeer.util.DisplayFormat.distanceValue(area.radiusMetres.toDouble())),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (assignedNames.isNotEmpty()) {
                    Text(
                        stringResource(R.string.geo_contacts_label, assignedNames.joinToString(", ")),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (toldNames.isNotEmpty()) {
                    Text(
                        stringResource(R.string.geo_tells_label, toldNames.joinToString(", ")),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (assignedNames.isEmpty() && toldNames.isEmpty()) {
                    Text(
                        stringResource(R.string.geo_no_contacts_assigned),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
        },
        trailingContent = {
            RowOverflowMenu(
                onEdit = onEdit,
                onDelete = onDelete,
                deleteLabel = stringResource(R.string.common_delete),
                onTellOthers = onTellOthers
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    ) {
        Text(area.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun AssignmentRow(
    assignment: AssignmentWithArea,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val triggerColor = when (assignment.triggerOn) {
        "ENTER" -> GeofenceEnter
        "EXIT" -> GeofenceExit
        else -> GeofenceBoth
    }
    val triggerLabel = when (assignment.triggerOn) {
        "ENTER" -> stringResource(R.string.geo_trigger_enter)
        "EXIT" -> stringResource(R.string.geo_trigger_exit)
        else -> stringResource(R.string.geo_trigger_both)
    }
    val rules = remember(assignment.scheduleRules) { assignment.scheduleRules.toScheduleRules() }
    val hasSchedule = rules.isNotEmpty()
    val ring = remember(assignment.polygon) { GeofencePolygon.decode(assignment.polygon) }

    ListItem(
        modifier = Modifier.clickable(onClick = onEdit),
        leadingContent = {
            Icon(Icons.Default.Fence, contentDescription = null, tint = triggerColor)
        },
        supportingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 2.dp)
            ) {
                Surface(
                    color = triggerColor.copy(alpha = 0.2f),
                    shape = MaterialTheme.shapes.extraSmall
                ) {
                    Text(
                        triggerLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = triggerColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (hasSchedule) {
                    Icon(Icons.Default.Schedule, null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(
                        pluralStringResource(R.plurals.geo_rules_count, rules.size, rules.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    if (ring != null) stringResource(R.string.geo_polygon_summary, ring.size)
                    else com.locapeer.util.DisplayFormat.distanceValue(assignment.radiusMetres.toDouble()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = assignment.active, onCheckedChange = onToggle)
                RowOverflowMenu(onEdit = onEdit, onDelete = onDelete, deleteLabel = stringResource(R.string.common_remove))
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    ) {
        Text(assignment.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

/** Overflow (⋮) menu offering Edit + a destructive Delete/Remove, matching the app-wide row idiom. */
@Composable
private fun RowOverflowMenu(
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    deleteLabel: String,
    onTellOthers: (() -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.cd_more_options))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.common_edit)) },
                leadingIcon = { Icon(Icons.Default.Edit, null, Modifier.size(18.dp)) },
                onClick = { expanded = false; onEdit() }
            )
            if (onTellOthers != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.geo_tell_title)) },
                    leadingIcon = { Icon(Icons.Default.Campaign, null, Modifier.size(18.dp)) },
                    onClick = { expanded = false; onTellOthers() }
                )
            }
            DropdownMenuItem(
                text = { Text(deleteLabel, color = MaterialTheme.colorScheme.error) },
                leadingIcon = {
                    Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                },
                onClick = { expanded = false; onDelete() }
            )
        }
    }
}

/** Result of an import or export, resolved to text during composition. */
private sealed interface ExchangeMessage {
    data object FileError : ExchangeMessage
    data object NoAreas : ExchangeMessage
    /** [skipped] counts entries that could not be used as well as areas that were here already. */
    data class Imported(val count: Int, val skipped: Int) : ExchangeMessage
}

/** Display name of a picked document, used as the fallback name for imported areas. */
internal fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
}.getOrNull()

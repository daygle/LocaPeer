package com.locapeer.geofence

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.locapeer.R
import com.locapeer.data.dao.AssignmentWithArea
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.sharing.AlertScheduleEditor
import com.locapeer.sharing.toScheduleRules
import com.locapeer.sharing.toSharingRules
import com.locapeer.util.GeofencePolygon
import kotlinx.serialization.json.Json

/** Assign a shared geofence area to the current contact and pick its enter/exit trigger. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssignmentDialog(
    existing: AssignmentWithArea?,
    areas: List<GeofenceEntity>,
    /** Areas the contact has another alert for. They can't be picked: saving would replace that alert. */
    takenAreaIds: Set<String>,
    onDismiss: () -> Unit,
    onSave: (geofenceId: String, triggerOn: String, scheduleRules: String, reportAtStart: Boolean) -> Unit
) {
    val (taken, free) = areas.partition { it.id in takenAreaIds }
    var selectedGeofenceId by remember {
        mutableStateOf(existing?.geofenceId ?: free.firstOrNull()?.id.orEmpty())
    }
    var triggerOn by remember { mutableStateOf(existing?.triggerOn ?: "ENTER") }
    var scheduleRules by remember {
        mutableStateOf(existing?.scheduleRules?.toScheduleRules() ?: emptyList())
    }
    var reportAtStart by remember { mutableStateOf(existing?.reportAtStart ?: false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    colors = locaPeerTopAppBarColors(),
                    title = { Text(if (existing != null) stringResource(R.string.geo_edit_assignment) else stringResource(R.string.geo_assign_title)) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_cancel))
                        }
                    },
                    actions = {
                        Button(
                            onClick = {
                                if (selectedGeofenceId.isNotEmpty()) {
                                    val rulesJson = Json.encodeToString(scheduleRules)
                                    onSave(selectedGeofenceId, triggerOn, rulesJson, reportAtStart)
                                }
                            },
                            enabled = selectedGeofenceId.isNotEmpty(),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Text(if (existing != null) stringResource(R.string.common_save) else stringResource(R.string.geo_assign_action))
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .selectableGroup()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.geo_select_area), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    free.forEach { area ->
                        AreaChoice(area, selected = selectedGeofenceId == area.id, onClick = { selectedGeofenceId = area.id })
                    }
                    if (taken.isNotEmpty()) {
                        Text(
                            stringResource(R.string.geo_section_assignments),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        taken.forEach { area -> AreaChoice(area, selected = false, onClick = null) }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp)

                TriggerSection(triggerOn, onTriggerChange = { triggerOn = it })

                HorizontalDivider(thickness = 0.5.dp)

                AlertScheduleEditor(
                    stringResource(R.string.peer_alert_schedule), scheduleRules, onRulesChange = { scheduleRules = it },
                    // An alert for leaving only has nothing to say about someone who is there.
                    reportAtStart = reportAtStart.takeIf { triggerOn != "EXIT" },
                    onReportAtStartChange = { reportAtStart = it }
                )
            }
        }
    }
}

/** One area to pick from; without [onClick] it is shown but can't be picked. */
@Composable
private fun AreaChoice(area: GeofenceEntity, selected: Boolean, onClick: (() -> Unit)?) {
    val ring = remember(area.polygon) { GeofencePolygon.decode(area.polygon) }
    Surface(
        onClick = onClick ?: {},
        enabled = onClick != null,
        shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().alpha(if (onClick != null) 1f else 0.5f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = selected,
                onClick = null, // Handled by Surface onClick
                enabled = onClick != null
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(area.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    if (ring != null) stringResource(R.string.geo_polygon_summary, ring.size)
                    else com.locapeer.util.DisplayFormat.distanceValue(area.radiusMetres.toDouble()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Enter / Exit / Both choice shared by the alert and announcement editors. */
@Composable
private fun TriggerSection(triggerOn: String, onTriggerChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.geo_trigger_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("ENTER", "EXIT", "BOTH").forEach { t ->
                val chipLabel = when (t) {
                    "ENTER" -> stringResource(R.string.geo_trigger_enter)
                    "EXIT" -> stringResource(R.string.geo_trigger_exit)
                    else -> stringResource(R.string.geo_trigger_both)
                }
                FilterChip(
                    selected = triggerOn == t,
                    onClick = { onTriggerChange(t) },
                    label = { Text(chipLabel) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

/**
 * "Notify Contacts": the contacts told when this user arrives at or leaves [area]. Nobody
 * is told until a contact is picked here, and clearing every contact turns it off again.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AnnouncementDialog(
    area: GeofenceEntity,
    existing: List<GeofenceAnnouncementEntity>,
    contacts: List<PeerEntity>,
    onDismiss: () -> Unit,
    onSave: (recipients: Set<String>, triggerOn: String, scheduleRules: String) -> Unit
) {
    var recipients by remember { mutableStateOf(existing.mapTo(mutableSetOf()) { it.recipientDeviceId }.toSet()) }
    var triggerOn by remember { mutableStateOf(existing.firstOrNull()?.triggerOn ?: "ENTER") }
    var scheduleRules by remember {
        mutableStateOf(existing.firstOrNull()?.scheduleRules?.toSharingRules() ?: emptyList())
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    colors = locaPeerTopAppBarColors(),
                    title = {
                        Text(
                            stringResource(R.string.geo_tell_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_cancel))
                        }
                    },
                    actions = {
                        Button(
                            onClick = { onSave(recipients, triggerOn, Json.encodeToString(scheduleRules)) },
                            enabled = recipients.isNotEmpty() || existing.isNotEmpty(),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                Text(
                    stringResource(R.string.geo_tell_desc, area.name),
                    style = MaterialTheme.typography.bodyMedium
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.geo_tell_contacts),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (contacts.isEmpty()) {
                        Text(
                            stringResource(R.string.contacts_empty_title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val unknownName = stringResource(R.string.geo_unknown)
                    contacts.forEach { contact ->
                        val checked = contact.deviceId in recipients
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .toggleable(value = checked, role = Role.Checkbox) { on ->
                                    recipients = if (on) recipients + contact.deviceId else recipients - contact.deviceId
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Spacer(Modifier.width(12.dp))
                            Text(contact.displayName.ifBlank { unknownName }, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp)

                TriggerSection(triggerOn, onTriggerChange = { triggerOn = it })

                HorizontalDivider(thickness = 0.5.dp)

                AlertScheduleEditor(
                    stringResource(R.string.peer_alert_schedule), scheduleRules, onRulesChange = { scheduleRules = it }
                )

                Text(
                    stringResource(R.string.geo_tell_limits),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

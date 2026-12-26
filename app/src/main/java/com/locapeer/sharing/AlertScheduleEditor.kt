package com.locapeer.sharing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.locapeer.R

/**
 * Optional time windows of an alert, shared by the geofence, "Notify Contacts" and proximity
 * editors. An empty list means the alert is active at all times. [reportAtStart] is the switch for
 * reporting someone who is already there when a window starts, or null for an alert without one.
 */
@Composable
internal fun AlertScheduleEditor(
    title: String,
    scheduleRules: List<ScheduleRule>,
    onRulesChange: (List<ScheduleRule>) -> Unit,
    titleStyle: TextStyle = MaterialTheme.typography.titleSmall,
    spacing: Dp = 8.dp,
    reportAtStart: Boolean? = null,
    onReportAtStartChange: (Boolean) -> Unit = {}
) {
    var editingRule by remember { mutableStateOf<ScheduleRule?>(null) }
    var isNewRule by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = titleStyle, color = MaterialTheme.colorScheme.primary)
            TextButton(onClick = { editingRule = newScheduleRule(); isNewRule = true }) {
                Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.geo_add_rule))
            }
        }

        if (scheduleRules.isEmpty()) {
            Text(
                stringResource(R.string.geo_alerts_all_times),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            scheduleRules.forEach { rule ->
                Card(
                    onClick = { editingRule = rule; isNewRule = false },
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            if (rule.label.isNotBlank()) {
                                Text(rule.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            }
                            Text(
                                "${SharingSchedule.formatDays(rule.days)} • ${SharingSchedule.formatTime(rule.startMinute)} - ${SharingSchedule.formatTime(rule.endMinute)}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        IconButton(onClick = { onRulesChange(scheduleRules.filter { it.id != rule.id }) }) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.schedule_cd_delete_rule), modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            if (reportAtStart != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(reportAtStart, role = Role.Switch, onValueChange = onReportAtStartChange)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.alert_report_at_start), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.alert_report_at_start_sub),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = reportAtStart, onCheckedChange = null)
                }
            }
        }
    }

    editingRule?.let { rule ->
        RuleEditDialog(
            rule = rule,
            onRuleChanged = { editingRule = it },
            onConfirm = {
                onRulesChange(
                    if (isNewRule) scheduleRules + rule
                    else scheduleRules.map { if (it.id == rule.id) rule else it }
                )
                editingRule = null
            },
            onDismiss = { editingRule = null }
        )
    }
}

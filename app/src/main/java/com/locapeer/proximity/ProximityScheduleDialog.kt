package com.locapeer.proximity

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.locapeer.R
import com.locapeer.sharing.AlertScheduleEditor
import com.locapeer.sharing.ScheduleRule

/**
 * Edits the schedule rules of a contact's proximity alert (shown from the contact's alert
 * settings). An empty rule list means the alert is active at all times.
 */
@Composable
fun ProximityScheduleDialog(
    initialRules: List<ScheduleRule>,
    initialReportAtStart: Boolean,
    onDismiss: () -> Unit,
    onSave: (rules: List<ScheduleRule>, reportAtStart: Boolean) -> Unit
) {
    var scheduleRules by remember { mutableStateOf(initialRules) }
    var reportAtStart by remember { mutableStateOf(initialReportAtStart) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.peer_alert_schedule)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                AlertScheduleEditor(
                    title = stringResource(R.string.prox_rules),
                    scheduleRules = scheduleRules,
                    onRulesChange = { scheduleRules = it },
                    titleStyle = MaterialTheme.typography.labelMedium,
                    spacing = 12.dp,
                    reportAtStart = reportAtStart,
                    onReportAtStartChange = { reportAtStart = it }
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(scheduleRules, reportAtStart) }) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

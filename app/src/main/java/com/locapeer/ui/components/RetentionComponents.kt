package com.locapeer.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.locapeer.R
import kotlin.math.roundToInt

/** Stored value for "never delete". */
private const val FOREVER = 0

/**
 * Retention durations offered by the selector, in days, from the shortest to "forever". Forever
 * is last so that every step to the left deletes more: next to one day, a slip of the thumb
 * would turn "never delete" into the shortest choice.
 */
internal val RETENTION_OPTIONS = listOf(1, 3, 7, 14, 30, 90, FOREVER)

/** Whether changing the retention [from] one value [to] another deletes data that is kept now. */
internal fun shortensRetention(from: Int, to: Int): Boolean =
    to != FOREVER && (from == FOREVER || to < from)

/**
 * Where the thumb stands for [days]. A restored backup can hold a value that is not a choice: it
 * gets the next longer one, or the longest number of days, but never "forever".
 */
internal fun retentionIndex(days: Int): Int {
    if (days == FOREVER) return RETENTION_OPTIONS.lastIndex
    val atLeast = RETENTION_OPTIONS.indexOfFirst { it >= days }
    return if (atLeast >= 0) atLeast else RETENTION_OPTIONS.lastIndex - 1
}

/** Localized label for a retention duration in days. */
@Composable
private fun retentionLabel(days: Int): String =
    if (days == FOREVER) stringResource(R.string.retention_forever)
    else pluralStringResource(R.plurals.retention_days, days, days)

/**
 * One kind of data: how long it is kept, and a button that deletes all of it now. Both the button
 * and a shorter retention delete for good, so each asks first.
 */
@Composable
fun RetentionRow(
    title: String,
    subtitle: String,
    selected: Int,
    onSelected: (Int) -> Unit,
    clearLabel: String,
    clearTitle: String,
    clearMessage: String,
    onClear: () -> Unit
) {
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var shorterDays by rememberSaveable { mutableStateOf<Int?>(null) }
    // Raised when a shorter retention is turned down, to put the thumb back.
    var declined by remember { mutableIntStateOf(0) }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        key(declined) {
            RetentionSelector(
                label = title,
                selected = selected,
                onSelected = { if (shortensRetention(selected, it)) shorterDays = it else onSelected(it) }
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { confirmClear = true },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(clearLabel, textAlign = TextAlign.Center)
        }
    }

    if (confirmClear) {
        ConfirmDeletionDialog(
            title = clearTitle,
            message = clearMessage,
            confirmLabel = stringResource(R.string.common_delete),
            onConfirm = { confirmClear = false; onClear() },
            onDismiss = { confirmClear = false }
        )
    }
    shorterDays?.let { days ->
        ConfirmDeletionDialog(
            title = title,
            message = stringResource(R.string.retention_keep_for, retentionLabel(days)) + "\n\n" +
                stringResource(R.string.retention_shorten_message),
            confirmLabel = stringResource(R.string.common_save),
            onConfirm = { shorterDays = null; onSelected(days) },
            onDismiss = { shorterDays = null; declined++ }
        )
    }
}

@Composable
private fun ConfirmDeletionDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun RetentionSelector(label: String, selected: Int, onSelected: (Int) -> Unit) {
    var sliderValue by remember(selected) { mutableFloatStateOf(retentionIndex(selected).toFloat()) }
    // A restored value can be outside the choices (see BackupValidation.settings): show it as
    // it is, not as the nearest choice, so the row never reports a retention other than the
    // one that is really stored. Touching the slider replaces it with a choice.
    var touched by remember(selected) { mutableStateOf(false) }
    val choice = RETENTION_OPTIONS[sliderValue.roundToInt().coerceIn(RETENTION_OPTIONS.indices)]
    val shownLabel = retentionLabel(if (touched) choice else selected)

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.retention_keep_for, shownLabel),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold
        )
        AppSlider(
            value = sliderValue,
            onValueChange = { touched = true; sliderValue = it },
            onValueChangeFinished = {
                val picked = RETENTION_OPTIONS[sliderValue.roundToInt().coerceIn(RETENTION_OPTIONS.indices)]
                if (picked != selected) onSelected(picked)
            },
            valueRange = 0f..RETENTION_OPTIONS.lastIndex.toFloat(),
            steps = RETENTION_OPTIONS.size - 2,
            // Without these a screen reader says only "slider" and a percentage.
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = label
                stateDescription = shownLabel
            }
        )
        // The ends of the scale; the slider itself already reads out the value.
        Row(
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            for (days in listOf(RETENTION_OPTIONS.first(), RETENTION_OPTIONS.last())) {
                Text(
                    retentionLabel(days),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

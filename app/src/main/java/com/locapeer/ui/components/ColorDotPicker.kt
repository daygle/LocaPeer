package com.locapeer.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** One choice in a [ColorDotPicker]: what it stands for, how it looks and what it is called. */
internal data class ColorDot<T>(val value: T, val color: Color, @param:StringRes val label: Int)

/**
 * A dot per colour, [perRow] to a row, under a [title]. The chosen one is also named beside the
 * title, for anyone who can't tell the dots apart.
 */
@Composable
internal fun <T> ColorDotPicker(
    title: @Composable () -> Unit,
    dots: List<ColorDot<T>>,
    selected: T,
    perRow: Int,
    onSelected: (T) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            title()
            // The dots say their own names to a screen reader.
            dots.firstOrNull { it.value == selected }?.let {
                Text(
                    stringResource(it.label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics { }
                )
            }
        }
        Column(modifier = Modifier.fillMaxWidth().selectableGroup()) {
            dots.chunked(perRow).forEach { row ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    row.forEach { dot ->
                        Dot(dot, dot.value == selected, Modifier.weight(1f)) { onSelected(dot.value) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Dot(dot: ColorDot<*>, isSelected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val name = stringResource(dot.label)
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(CircleShape)
            .selectable(isSelected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier.size(32.dp).background(dot.color, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (isSelected) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    // Black where white would be hard to see, as on yellow.
                    tint = if (dot.color.luminance() > 0.3f) Color.Black else Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

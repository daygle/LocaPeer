package com.locapeer.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.Block
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.locapeer.R
import com.locapeer.util.lastEmoji

/** Ones every Android version this app runs on can draw. The empty one is for none. */
private val CHOICES = listOf(
    "", "🐶", "🐱", "🐻", "🦊", "🐼",
    "🦁", "🐸", "🦄", "🐝", "😀", "😎",
    "🤓", "🤖", "🚗", "🚲", "⛵", "✈️",
    "⚽", "🏀", "🎸", "⭐", "❤️", "🏠"
)
private const val PER_ROW = 6

/** Picks the emoji on the user's own pin, or empty for the initial of their name. */
@Composable
internal fun PinEmojiPicker(selected: String, onSelected: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text(stringResource(R.string.settings_map_pin_emoji), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.settings_map_pin_emoji_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Column(modifier = Modifier.fillMaxWidth().selectableGroup()) {
            CHOICES.chunked(PER_ROW).forEach { row ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    row.forEach { emoji ->
                        Choice(emoji, emoji == selected, Modifier.weight(1f)) { onSelected(emoji) }
                    }
                }
            }
        }
        // Any other one, from the keyboard. Empty while one of the choices above is picked.
        val other = selected.takeIf { it !in CHOICES }.orEmpty()
        var text by remember(other) { mutableStateOf(other) }
        OutlinedTextField(
            value = text,
            onValueChange = { typed ->
                if (typed.isEmpty()) {
                    text = ""
                    if (other.isNotEmpty()) onSelected("")
                } else {
                    // A new one replaces the last, and anything else is left out.
                    lastEmoji(typed)?.let {
                        text = if (it in CHOICES) "" else it
                        onSelected(it)
                    }
                }
            },
            label = { Text(stringResource(R.string.settings_map_pin_emoji_other)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun Choice(emoji: String, isSelected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(CircleShape)
            .selectable(isSelected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier.size(44.dp).then(
                if (isSelected) Modifier
                    .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape)
                    .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                else Modifier
            ),
            contentAlignment = Alignment.Center
        ) {
            if (emoji.isEmpty()) {
                Icon(
                    Icons.Default.Block,
                    contentDescription = stringResource(R.string.settings_map_pin_emoji_none),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(emoji, style = MaterialTheme.typography.titleLarge, maxLines = 1)
            }
        }
    }
}

package com.locapeer.settings

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.core.graphics.toColorInt
import com.locapeer.R
import com.locapeer.ui.components.ColorDot
import com.locapeer.ui.components.ColorDotPicker

private fun dot(hex: String, @StringRes label: Int) = ColorDot(hex, Color(hex.toColorInt()), label)

private val DOTS = listOf(
    dot("#E53935", R.string.color_red),
    dot("#F57C00", R.string.settings_bubble_color_orange),
    dot("#F9A825", R.string.color_yellow),
    dot("#388E3C", R.string.settings_bubble_color_green),
    dot("#00897B", R.string.color_teal),
    dot("#0097A7", R.string.color_cyan),
    dot("#1976D2", R.string.settings_bubble_color_blue),
    dot("#303F9F", R.string.color_dark_blue),
    dot("#7B1FA2", R.string.settings_bubble_color_purple),
    dot("#C2185B", R.string.settings_bubble_color_pink),
    dot("#5D4037", R.string.color_brown),
    dot("#455A64", R.string.color_grey)
)

/** Picks the colour of the user's own pin, as a hex string. */
@Composable
internal fun PinColorPicker(selected: String, onSelected: (String) -> Unit) = ColorDotPicker(
    title = { Text(stringResource(R.string.settings_map_pin_colour), style = MaterialTheme.typography.bodyLarge) },
    dots = DOTS,
    selected = selected,
    perRow = 6,
    onSelected = onSelected
)

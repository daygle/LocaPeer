package com.locapeer.geofence

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.locapeer.R
import com.locapeer.ui.components.ColorDot
import com.locapeer.ui.components.ColorDotPicker

private val DOTS = GeofenceColor.entries.map { ColorDot(it, it.color, it.label) }

/** Picks the colour an area has on the map. */
@Composable
internal fun GeofenceColorPicker(selected: GeofenceColor, onSelected: (GeofenceColor) -> Unit) = ColorDotPicker(
    title = {
        Text(
            stringResource(R.string.geo_color),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
    },
    dots = DOTS,
    selected = selected,
    perRow = DOTS.size,
    onSelected = onSelected
)

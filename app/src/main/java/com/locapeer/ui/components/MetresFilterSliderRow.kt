package com.locapeer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.locapeer.R
import com.locapeer.util.DisplayFormat
import kotlin.math.roundToInt

/**
 * A labelled 0-500 m slider used for the distance/accuracy filters. Shows "Off" at 0 and the
 * unit-aware distance otherwise, and only commits on release so the setting isn't rewritten on
 * every drag frame.
 */
@Composable
fun MetresFilterSliderRow(
    title: String,
    subtitle: String,
    valueMeters: Int,
    onCommit: (Int) -> Unit,
    horizontalPadding: Dp = 20.dp,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 12.dp)
    ) {
        var value by remember(valueMeters) { mutableFloatStateOf(valueMeters.toFloat()) }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (value.roundToInt() == 0) stringResource(R.string.common_off)
                else DisplayFormat.distanceValue(value.roundToInt().toDouble()),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AppSlider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = { onCommit(value.roundToInt()) },
            valueRange = 0f..500f,
            steps = 19,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

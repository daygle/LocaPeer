package com.locapeer.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.locapeer.map.PinStyle
import com.locapeer.map.contactColor
import com.locapeer.map.pinSymbol

/**
 * A contact's emoji or initial on a circle in the colour of their pin on the map. [pin] is the style
 * their last location came with, or null for none.
 */
@Composable
internal fun ContactAvatar(
    name: String,
    pin: PinStyle?,
    size: Dp = 48.dp,
    style: TextStyle = MaterialTheme.typography.titleMedium
) {
    // Opaque, as a contact can send any hex colour.
    val color = Color(contactColor(name, pin?.color.orEmpty())).copy(alpha = 1f)
    Box(
        modifier = Modifier.size(size).background(color, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            remember(name, pin?.emoji) { pinSymbol(name, pin?.emoji.orEmpty()) },
            style = style,
            fontWeight = FontWeight.Bold,
            color = readableOn(color)
        )
    }
}

package com.locapeer.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.locapeer.map.contactColor

/**
 * A contact's initial on a circle in the colour of their pin on the map. [pinColor] is the one
 * their last location came with; null or empty picks one from their name, as the map does.
 */
@Composable
internal fun ContactAvatar(
    name: String,
    pinColor: String?,
    size: Dp = 48.dp,
    style: TextStyle = MaterialTheme.typography.titleMedium
) {
    // Opaque, as a contact can send any hex colour.
    val color = Color(contactColor(name, pinColor.orEmpty())).copy(alpha = 1f)
    Box(
        modifier = Modifier.size(size).background(color, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
            style = style,
            fontWeight = FontWeight.Bold,
            // Black where white would be hard to read, as on yellow.
            color = if (color.luminance() > 0.3f) Color.Black else Color.White
        )
    }
}

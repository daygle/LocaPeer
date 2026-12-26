package com.locapeer.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/** Black or white, whichever is easy to see on [background]: black on yellow, say. */
internal fun readableOn(background: Color): Color =
    if (background.luminance() > 0.3f) Color.Black else Color.White

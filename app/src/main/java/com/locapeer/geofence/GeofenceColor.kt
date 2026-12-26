package com.locapeer.geofence

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import com.locapeer.R

/**
 * The colours an area can be drawn in. A fixed set, so each one is known to show on the light and
 * the dark map. [id] is what is stored, backed up and exported.
 */
enum class GeofenceColor(val id: String, private val rgb: Int, @param:StringRes val label: Int) {
    PURPLE("PURPLE", 0x9C27B0, R.string.settings_bubble_color_purple),
    BLUE("BLUE", 0x1976D2, R.string.settings_bubble_color_blue),
    GREEN("GREEN", 0x2E7D32, R.string.settings_bubble_color_green),
    ORANGE("ORANGE", 0xE65100, R.string.settings_bubble_color_orange),
    PINK("PINK", 0xE91E63, R.string.settings_bubble_color_pink);

    val color: Color get() = Color(argb(255))

    /** The colour as an ARGB int with [alpha] from 0 to 255, for the map. */
    fun argb(alpha: Int): Int = (alpha shl 24) or rgb

    companion object {
        /** Every area had this colour before there was a choice. */
        val DEFAULT = PURPLE

        /** [DEFAULT] for a value this version doesn't know, such as one from an edited file. */
        fun fromId(id: String?): GeofenceColor = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

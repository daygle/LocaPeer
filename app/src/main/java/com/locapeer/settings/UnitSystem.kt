package com.locapeer.settings

import androidx.annotation.StringRes
import com.locapeer.R

/**
 * Preset for the speed, distance and elevation units. The three are still stored (and backed
 * up) separately, so mixes chosen before the presets existed, and older backups, keep working.
 */
enum class UnitSystem(
    @StringRes val labelRes: Int,
    val imperialSpeed: Boolean,
    val imperialDistance: Boolean,
    val imperialElevation: Boolean,
) {
    METRIC(R.string.settings_units_metric, false, false, false),
    IMPERIAL(R.string.settings_units_imperial, true, true, true),

    /** Road speeds in mph, everything else metric. */
    UK(R.string.settings_units_uk, true, false, false);

    companion object {
        /** The preset with exactly these units, or null for a mix no preset covers. */
        fun from(imperialSpeed: Boolean, imperialDistance: Boolean, imperialElevation: Boolean): UnitSystem? =
            entries.firstOrNull {
                it.imperialSpeed == imperialSpeed &&
                    it.imperialDistance == imperialDistance &&
                    it.imperialElevation == imperialElevation
            }
    }
}

/** Speed, distance and elevation unit symbols, untranslated like the readings themselves. */
internal fun unitSymbols(imperialSpeed: Boolean, imperialDistance: Boolean, imperialElevation: Boolean): String =
    listOf(
        if (imperialSpeed) "mph" else "km/h",
        if (imperialDistance) "ft/mi" else "m/km",
        if (imperialElevation) "ft" else "m",
    ).joinToString(" · ")

package com.locapeer.map

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocationDisabled
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.locapeer.R
import com.locapeer.onboarding.PermissionManager

private const val PREFS = "map_warnings"
private const val DISMISSED_MS = 7 * 24 * 60 * 60_000L // a week

/**
 * What the map warns about, most serious first. Setup asks for all of these only once, and apart
 * from late or missing updates nothing else shows that one is refused or was taken back.
 */
internal enum class MapWarning(
    @param:StringRes val title: Int,
    @param:StringRes val message: Int,
    @param:StringRes val action: Int,
    val icon: ImageVector,
    /** One that isn't stays until it is fixed: nothing is shared at all. */
    val dismissible: Boolean = true,
) {
    LOCATION_PERMISSION(
        R.string.history_reject_permission_denied, R.string.perm_location_denied,
        R.string.scan_grant_permission, Icons.Default.LocationDisabled, dismissible = false
    ),

    /** The device's own location switch. */
    LOCATION_OFF(
        R.string.map_location_off_title, R.string.map_location_off_message,
        R.string.map_location_off_action, Icons.Default.LocationOff, dismissible = false
    ),
    BACKGROUND_LOCATION(
        R.string.perm_background_location_title, R.string.onboarding_bg_location_desc,
        R.string.map_location_off_action, Icons.Default.LocationDisabled
    ),
    NOTIFICATIONS(
        R.string.perm_notifications_title, R.string.perm_notifications_denied,
        R.string.map_location_off_action, Icons.Default.NotificationsOff
    ),
    BATTERY(
        R.string.settings_battery_optimization, R.string.onboarding_battery_desc,
        R.string.onboarding_disable_optimizations, Icons.Default.BatteryAlert
    );

    /** [sharing]: whether location sharing is on. Without it the permissions for it aren't missed. */
    private fun applies(context: Context, sharing: Boolean): Boolean = when (this) {
        LOCATION_PERMISSION -> sharing && !PermissionManager.hasLocationPermission(context)
        LOCATION_OFF -> PermissionManager.hasLocationPermission(context) &&
            !PermissionManager.isLocationServicesEnabled(context)
        BACKGROUND_LOCATION -> sharing && PermissionManager.hasLocationPermission(context) &&
            !PermissionManager.canLocateWhenClosed(context)
        NOTIFICATIONS -> !NotificationManagerCompat.from(context).areNotificationsEnabled()
        BATTERY -> !PermissionManager.isIgnoringBatteryOptimizations(context)
    }

    /** Hides it for a week, or until the problem was fixed and has come back; or for good ([forever]). */
    fun dismiss(context: Context, forever: Boolean = false, nowMs: Long = System.currentTimeMillis()) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putLong(name, if (forever) Long.MAX_VALUE else nowMs + DISMISSED_MS) }

    companion object {
        /** The one to show, if any. */
        fun current(context: Context, sharing: Boolean, nowMs: Long = System.currentTimeMillis()): MapWarning? {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val hiddenUntil = entries.associateWith { sp.getLong(it.name, 0L) }
            val (applying, fixed) = entries.partition { it.applies(context, sharing) }
            // With sharing off, a permission that is still refused only looks fixed.
            val over = fixed.filter { sharing && hiddenUntil[it] != 0L && hiddenUntil[it] != Long.MAX_VALUE }
            if (over.isNotEmpty()) sp.edit { over.forEach { remove(it.name) } }
            return applying.firstOrNull { hiddenUntil.getValue(it) <= nowMs }
        }

        /** Part of "Delete Identity & Erase All Data". */
        fun clearAll(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
    }
}

/** Shows [warning] at the top of the map, clear of the status bar; nothing if it is null. */
@Composable
internal fun MapWarningBanner(
    warning: MapWarning?,
    onFix: (MapWarning) -> Unit,
    onDismiss: (MapWarning, forever: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedContent(warning, modifier.fillMaxWidth(), label = "map_warning") { shown ->
        if (shown == null) return@AnimatedContent
        val colors = MaterialTheme.colorScheme
        Surface(
            color = if (shown.dismissible) colors.tertiaryContainer else colors.errorContainer,
            contentColor = if (shown.dismissible) colors.onTertiaryContainer else colors.onErrorContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(shown.icon, contentDescription = null, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(shown.title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(stringResource(shown.message), style = MaterialTheme.typography.bodySmall)
                    }
                    if (shown.dismissible) {
                        IconButton(onClick = { onDismiss(shown, false) }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.history_cd_dismiss))
                        }
                    }
                }
                // The labels are long in some languages: one goes below the other if need be.
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    if (shown.dismissible) {
                        TextButton(
                            onClick = { onDismiss(shown, true) },
                            colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
                        ) { Text(stringResource(R.string.map_warning_never)) }
                    }
                    Button(
                        onClick = { onFix(shown) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (shown.dismissible) colors.tertiary else colors.error,
                            contentColor = if (shown.dismissible) colors.onTertiary else colors.onError
                        )
                    ) { Text(stringResource(shown.action)) }
                }
            }
        }
    }
}

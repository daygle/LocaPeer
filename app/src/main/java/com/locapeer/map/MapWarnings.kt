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
import androidx.compose.material.icons.filled.NotificationsPaused
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Warning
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.locapeer.R
import com.locapeer.onboarding.PermissionManager
import com.locapeer.sos.SosTrouble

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

    /** Only the location service keeps the app running in the background, to hear from contacts. */
    ALERTS_NEED_SHARING(
        R.string.settings_share_location, R.string.map_alerts_need_sharing,
        R.string.map_location_off_action, Icons.Default.NotificationsPaused
    ),
    BATTERY(
        R.string.settings_battery_optimization, R.string.onboarding_battery_desc,
        R.string.onboarding_disable_optimizations, Icons.Default.BatteryAlert
    );

    /**
     * [sharing]: whether location sharing is on. Without it the permissions for it aren't missed.
     * [alerts]: whether any geofence or proximity alert about a contact is on.
     */
    private fun applies(context: Context, sharing: Boolean, alerts: Boolean): Boolean = when (this) {
        LOCATION_PERMISSION -> sharing && !PermissionManager.hasLocationPermission(context)
        LOCATION_OFF -> PermissionManager.hasLocationPermission(context) &&
            !PermissionManager.isLocationServicesEnabled(context)
        BACKGROUND_LOCATION -> sharing && PermissionManager.hasLocationPermission(context) &&
            !PermissionManager.canLocateWhenClosed(context)
        NOTIFICATIONS -> !NotificationManagerCompat.from(context).areNotificationsEnabled()
        ALERTS_NEED_SHARING -> alerts && !sharing
        BATTERY -> !PermissionManager.isIgnoringBatteryOptimizations(context)
    }

    /** Hides it for a week, or until the problem was fixed and has come back; or for good ([forever]). */
    fun dismiss(context: Context, forever: Boolean = false, nowMs: Long = System.currentTimeMillis()) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putLong(name, if (forever) Long.MAX_VALUE else nowMs + DISMISSED_MS) }

    companion object {
        /** The one to show, if any. */
        fun current(
            context: Context, sharing: Boolean, alerts: Boolean, nowMs: Long = System.currentTimeMillis()
        ): MapWarning? {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val hiddenUntil = entries.associateWith { sp.getLong(it.name, 0L) }
            val (applying, fixed) = entries.partition { it.applies(context, sharing, alerts) }
            // With sharing off, a permission that is still refused only looks fixed.
            val over = fixed.filter { sharing && hiddenUntil[it] != 0L && hiddenUntil[it] != Long.MAX_VALUE }
            if (over.isNotEmpty()) sp.edit { over.forEach { remove(it.name) } }
            return applying.firstOrNull { hiddenUntil.getValue(it) <= nowMs }
        }

        /** Part of "Delete Identity & Erase All Data". */
        fun clearAll(context: Context) {
            check(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().clear().commit()
            ) { "Could not clear map warnings" }
        }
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
        WarningCard(
            title = stringResource(shown.title),
            message = stringResource(shown.message),
            icon = shown.icon,
            serious = !shown.dismissible,
            onClose = if (shown.dismissible) ({ onDismiss(shown, false) }) else null,
            onNever = if (shown.dismissible) ({ onDismiss(shown, true) }) else null,
            action = stringResource(shown.action),
            onAction = { onFix(shown) }
        )
    }
}

/** Shows what is wrong with the user's own SOS, in the same place and before anything else. */
@Composable
internal fun SosTroubleBanner(
    trouble: SosTrouble,
    /** The device's own location switch is off, which can be the reason. */
    locationOff: Boolean,
    onTryAgain: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onGiveUp: () -> Unit,
    modifier: Modifier = Modifier
) {
    val notStarted = trouble == SosTrouble.NOT_STARTED
    val openSettings = trouble == SosTrouble.NO_LOCATION && locationOff
    WarningCard(
        title = stringResource(trouble.title),
        message = listOfNotNull(
            if (openSettings) R.string.map_location_off_title else trouble.reason, trouble.advice
        ).map { stringResource(it) }.joinToString("\n"),
        icon = Icons.Default.Warning,
        serious = true,
        onClose = if (notStarted) onGiveUp else null,
        action = when {
            notStarted -> stringResource(R.string.common_try_again)
            openSettings -> stringResource(R.string.map_location_off_action)
            else -> null
        },
        onAction = if (notStarted) onTryAgain else onOpenLocationSettings,
        // Read out at once by a screen reader.
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Assertive }
    )
}

@Composable
private fun WarningCard(
    title: String,
    message: String,
    icon: ImageVector,
    serious: Boolean,
    onClose: (() -> Unit)?,
    action: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    onNever: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = if (serious) colors.errorContainer else colors.tertiaryContainer,
        contentColor = if (serious) colors.onErrorContainer else colors.onTertiaryContainer,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            Modifier
                .statusBarsPadding()
                .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = if (action == null) 12.dp else 4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(message, style = MaterialTheme.typography.bodySmall)
                }
                if (onClose != null) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.history_cd_dismiss))
                    }
                }
            }
            if (action == null) return@Column
            // The labels are long in some languages: one goes below the other if need be.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (onNever != null) {
                    TextButton(
                        onClick = onNever,
                        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
                    ) { Text(stringResource(R.string.map_warning_never)) }
                }
                Button(
                    onClick = onAction,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (serious) colors.error else colors.tertiary,
                        contentColor = if (serious) colors.onError else colors.onTertiary
                    )
                ) { Text(action) }
            }
        }
    }
}

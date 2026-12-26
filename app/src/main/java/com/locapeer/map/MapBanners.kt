package com.locapeer.map

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.locapeer.R
import com.locapeer.onboarding.PermissionManager

/**
 * Whether to warn that battery optimization is on. Setup asks to turn it off only once, and a
 * phone that stops the app in the background gives no other sign than late or missing updates.
 */
internal object BatteryWarning {
    private const val PREFS = "battery_warning"
    private const val KEY_DISMISSED = "dismissed"

    /** Once dismissed it stays away, unless the exemption is given and later taken back. */
    fun isDue(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dismissed = sp.getBoolean(KEY_DISMISSED, false)
        if (!PermissionManager.isIgnoringBatteryOptimizations(context)) return !dismissed
        if (dismissed) clearAll(context)
        return false
    }

    fun dismiss(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_DISMISSED, true) }

    /** Also part of "Delete Identity & Erase All Data". */
    fun clearAll(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
}

/** Shown while battery optimization can stop the app in the background. */
@Composable
internal fun BatteryBanner(visible: Boolean, onFix: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    BannerFrame(visible, modifier) {
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.BatteryAlert, contentDescription = null, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(12.dp))
                    BannerText(
                        title = stringResource(R.string.settings_battery_optimization),
                        message = stringResource(R.string.onboarding_battery_desc)
                    )
                }
                // The labels are long in some languages: one goes below the other if need be.
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    TextButton(
                        onClick = onDismiss,
                        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
                    ) { Text(stringResource(R.string.history_cd_dismiss)) }
                    Button(
                        onClick = onFix,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.tertiary,
                            contentColor = MaterialTheme.colorScheme.onTertiary
                        )
                    ) { Text(stringResource(R.string.onboarding_disable_optimizations)) }
                }
            }
        }
    }
}

@Composable
private fun BannerFrame(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut()
    ) { content() }
}

@Composable
private fun BannerText(title: String, message: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * A dismiss-free warning shown at the very top of the map when the device's location master
 * switch is off. Location fixes never arrive in that state, so the map would otherwise look
 * broken with no explanation; this tells the user what's wrong and routes them to fix it.
 */
@Composable
internal fun LocationOffBanner(visible: Boolean, onEnable: () -> Unit, modifier: Modifier = Modifier) {
    BannerFrame(visible, modifier) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.LocationOff,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(12.dp))
                BannerText(
                    title = stringResource(R.string.map_location_off_title),
                    message = stringResource(R.string.map_location_off_message),
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onEnable,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.map_location_off_action))
                }
            }
        }
    }
}

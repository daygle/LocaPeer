package com.locapeer.settings

import androidx.compose.foundation.text.input.clearText
import com.locapeer.ui.components.AppSlider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.shouldShowRationale
import com.locapeer.data.entity.PeerEntity
import com.locapeer.ui.components.CardDivider
import com.locapeer.ui.components.ChoiceOption
import com.locapeer.ui.components.MapLocationPicker
import com.locapeer.ui.components.SingleChoiceDialog
import com.locapeer.ui.navTabLabel
import com.locapeer.ui.components.RetentionRow
import com.locapeer.ui.components.SettingsCard
import com.locapeer.ui.components.SettingsRow
import com.locapeer.ui.components.SwitchRow
import com.locapeer.ui.components.TimePickerDialog
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import kotlin.math.roundToInt

/**
 * The Settings landing page routes into these focused, single-purpose screens rather than
 * showing every control on one long scroll. Each screen owns just its own section's card,
 * dialogs and state, and shares the same [SettingsViewModel] (backed by DataStore/DB, so
 * separate instances stay in sync).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSubScreen(
    title: String,
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!settingsAccessGranted(vm, onNavigateBack)) return

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                colors = locaPeerTopAppBarColors(),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

// ─── Location ────────────────────────────────────────────────────────────────

@Composable
fun LocationSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToGlobalSchedule: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()

    var showIntervalsDialog by remember { mutableStateOf(false) }
    var showLiveIntervalDialog by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_location), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.LocationOn,
            headerTitle = stringResource(R.string.settings_section_location)
        ) {
            // Can't be switched off while supervised: it would stop location reaching the
            // supervisor (see SettingsViewModel.setHeartbeatEnabled). Switching on stays allowed.
            val sharingLocked = settings.supervisionActive && settings.heartbeatEnabled
            SwitchRow(
                title = stringResource(R.string.settings_share_location),
                subtitle = if (settings.heartbeatEnabled) stringResource(R.string.settings_broadcasting) else stringResource(R.string.settings_not_broadcasting),
                checked = settings.heartbeatEnabled,
                onCheckedChange = { vm.setHeartbeatEnabled(it) },
                enabled = !sharingLocked
            )
            if (sharingLocked) {
                Text(
                    stringResource(R.string.peer_sharing_supervisor_locked),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )
            }
            // Without Activity Recognition the app has to poll location more often to notice
            // the user setting off, so while sharing is on, offer the permission right here.
            if (settings.heartbeatEnabled && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                MotionDetectionBatteryRow()
            }
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_update_cadence),
                subtitle = stringResource(R.string.settings_update_cadence_subtitle),
                onClick = { showIntervalsDialog = true }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_sharing_schedule),
                value = if (settings.globalScheduleRules.isEmpty()) stringResource(R.string.settings_always_on)
                else androidx.compose.ui.res.pluralStringResource(R.plurals.settings_schedule_rule_count, settings.globalScheduleRules.size, settings.globalScheduleRules.size),
                onClick = onNavigateToGlobalSchedule
            )
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_allow_live_boost),
                subtitle = stringResource(R.string.settings_allow_live_boost_subtitle),
                checked = settings.allowLiveBoost,
                onCheckedChange = { vm.setAllowLiveBoost(it) }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_live_update_interval),
                subtitle = stringResource(R.string.settings_live_update_interval_subtitle),
                value = stringResource(R.string.settings_seconds_short, settings.liveUpdateIntervalSeconds),
                enabled = settings.allowLiveBoost,
                onClick = { showLiveIntervalDialog = true }
            )
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_request_live_boost),
                subtitle = stringResource(R.string.settings_request_live_boost_subtitle),
                checked = settings.requestLiveBoost,
                onCheckedChange = { vm.setRequestLiveBoost(it) }
            )
            CardDivider()
            MetresFilterSliderRow(
                title = stringResource(R.string.settings_min_distance_filtering),
                subtitle = stringResource(R.string.settings_min_distance_filtering_subtitle),
                valueMeters = settings.historyMinDistanceMeters,
                onCommit = { vm.setHistoryMinDistanceMeters(it) }
            )
            CardDivider()
            MetresFilterSliderRow(
                title = stringResource(R.string.settings_discard_low_accuracy),
                subtitle = stringResource(R.string.settings_discard_low_accuracy_subtitle),
                valueMeters = settings.sendMaxAccuracyMeters,
                onCommit = { vm.setSendMaxAccuracyMeters(it) }
            )
            CardDivider()
            MetresFilterSliderRow(
                title = stringResource(R.string.settings_hide_low_accuracy),
                subtitle = stringResource(R.string.settings_hide_low_accuracy_subtitle),
                valueMeters = settings.historyMaxAccuracyMeters,
                onCommit = { vm.setHistoryMaxAccuracyMeters(it) }
            )
        }
    }

    if (showLiveIntervalDialog) {
        SingleChoiceDialog(
            title = stringResource(R.string.settings_live_update_interval),
            options = com.locapeer.beacon.LIVE_UPDATE_INTERVAL_OPTIONS_S.map {
                ChoiceOption(it, stringResource(R.string.settings_seconds_short, it))
            },
            isSelected = { it == settings.liveUpdateIntervalSeconds },
            onSelected = { vm.setLiveUpdateIntervalSeconds(it); showLiveIntervalDialog = false },
            onDismiss = { showLiveIntervalDialog = false }
        )
    }

    if (showIntervalsDialog) {
        AlertDialog(
            onDismissRequest = { showIntervalsDialog = false },
            title = { Text(stringResource(R.string.settings_update_cadence)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(stringResource(R.string.settings_update_cadence_dialog_message),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                    IntervalSlider(stringResource(R.string.motion_stationary), settings.stationaryIntervalMinutes, 5f..60f, 10) { vm.updateIntervals(stationary = it) }
                    IntervalSlider(stringResource(R.string.motion_walking), settings.walkingIntervalMinutes, 1f..15f, 13) { vm.updateIntervals(walking = it) }
                    IntervalSlider(stringResource(R.string.motion_running), settings.runningIntervalMinutes, 1f..10f, 8) { vm.updateIntervals(running = it) }
                    IntervalSlider(stringResource(R.string.motion_cycling), settings.cyclingIntervalMinutes, 1f..10f, 8) { vm.updateIntervals(cycling = it) }
                    IntervalSlider(stringResource(R.string.motion_driving), settings.drivingIntervalMinutes, 1f..10f, 8) { vm.updateIntervals(driving = it) }
                    IntervalSlider(stringResource(R.string.settings_low_battery), settings.lowBatteryIntervalMinutes, 15f..120f, 6) { vm.updateIntervals(lowBattery = it) }

                    TextButton(
                        onClick = { vm.resetIntervals() },
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) { Text(stringResource(R.string.settings_update_cadence_reset)) }
                }
            },
            confirmButton = { TextButton(onClick = { showIntervalsDialog = false }) { Text(stringResource(R.string.common_done)) } }
        )
    }
}

// ─── Privacy ─────────────────────────────────────────────────────────────────

@Composable
fun PrivacySettingsScreen(
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()

    var showQuietStartPicker by remember { mutableStateOf(false) }
    var showQuietEndPicker by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_privacy), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.PrivacyTip,
            headerTitle = stringResource(R.string.settings_section_privacy)
        ) {
            SwitchRow(
                title = stringResource(R.string.settings_notify_when_tracked),
                subtitle = stringResource(R.string.settings_notify_when_tracked_subtitle),
                checked = settings.notifyOnTrackingAlerts,
                onCheckedChange = { vm.setNotifyOnTrackingAlerts(it) }
            )
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_notify_when_watched),
                subtitle = stringResource(R.string.settings_notify_when_watched_subtitle),
                checked = settings.notifyWhenWatched,
                onCheckedChange = { vm.setNotifyWhenWatched(it) }
            )
        }

        SettingsCard(
            headerIcon = Icons.Default.Notifications,
            headerTitle = stringResource(R.string.settings_notifications_title)
        ) {
            SwitchRow(
                title = stringResource(R.string.settings_message_notifications),
                subtitle = stringResource(R.string.settings_message_notifications_subtitle),
                checked = settings.messageNotificationsEnabled,
                onCheckedChange = { vm.setMessageNotificationsEnabled(it) }
            )
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_alert_notifications),
                subtitle = stringResource(R.string.settings_alert_notifications_subtitle),
                checked = settings.alertNotificationsEnabled,
                onCheckedChange = { vm.setAlertNotificationsEnabled(it) }
            )
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_quiet_hours),
                subtitle = stringResource(R.string.settings_quiet_hours_subtitle),
                checked = settings.quietHoursEnabled,
                onCheckedChange = { vm.setQuietHoursEnabled(it) }
            )
            if (settings.quietHoursEnabled) {
                CardDivider()
                SettingsRow(
                    title = stringResource(R.string.settings_quiet_hours_start),
                    // Window ends are exclusive ("until 08:00"); show end as hh:mm too -
                    // no special "arrival" wording, which is harder to translate.
                    value = com.locapeer.util.DisplayFormat.clockMinute(settings.quietStartMinute),
                    onClick = { showQuietStartPicker = true }
                )
                CardDivider()
                SettingsRow(
                    title = stringResource(R.string.settings_quiet_hours_end),
                    value = com.locapeer.util.DisplayFormat.clockMinute(settings.quietEndMinute),
                    onClick = { showQuietEndPicker = true }
                )
            }
        }
    }

    if (showQuietStartPicker) {
        TimePickerDialog(
            initialMinute = settings.quietStartMinute,
            title = stringResource(R.string.settings_quiet_hours_start),
            onConfirm = { minute ->
                vm.setQuietHoursWindow(minute, settings.quietEndMinute)
                showQuietStartPicker = false
            },
            onDismiss = { showQuietStartPicker = false }
        )
    }
    if (showQuietEndPicker) {
        TimePickerDialog(
            initialMinute = settings.quietEndMinute,
            title = stringResource(R.string.settings_quiet_hours_end),
            onConfirm = { minute ->
                vm.setQuietHoursWindow(settings.quietStartMinute, minute)
                showQuietEndPicker = false
            },
            onDismiss = { showQuietEndPicker = false }
        )
    }
}

// ─── Security ─────────────────────────────────────────────────────────────────

@Composable
fun SecuritySettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToPermissions: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val peers by vm.peers.collectAsStateWithLifecycle()
    val disableState by vm.disableState.collectAsStateWithLifecycle()

    var showSupervisedSetup by remember { mutableStateOf(false) }
    var showDisableSupervisedConfirm by remember { mutableStateOf(false) }
    var showLockTimeoutDialog by remember { mutableStateOf(false) }
    var showEraseIdentityWarning by remember { mutableStateOf(false) }
    var showEraseIdentityFinalConfirm by remember { mutableStateOf(false) }
    val erasingAllData by vm.erasingAllData.collectAsStateWithLifecycle()

    SettingsSubScreen(stringResource(R.string.settings_section_security), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.Shield,
            headerTitle = stringResource(R.string.settings_section_security)
        ) {
            SwitchRow(
                title = stringResource(R.string.settings_app_lock),
                subtitle = stringResource(R.string.settings_app_lock_subtitle),
                checked = settings.appLockEnabled,
                onCheckedChange = { vm.setAppLockEnabled(it) }
            )
            if (settings.appLockEnabled) {
                CardDivider()
                SettingsRow(
                    title = stringResource(R.string.settings_app_lock_timeout),
                    value = when (settings.appLockTimeoutSeconds) {
                        0 -> stringResource(R.string.settings_app_lock_timeout_immediate)
                        30 -> stringResource(R.string.settings_app_lock_timeout_30s)
                        60 -> stringResource(R.string.settings_app_lock_timeout_1m)
                        else -> stringResource(R.string.settings_app_lock_timeout_5m)
                    },
                    onClick = { showLockTimeoutDialog = true }
                )
            }
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_permissions),
                subtitle = stringResource(R.string.settings_permissions_subtitle),
                onClick = onNavigateToPermissions
            )
            CardDivider()
            if (settings.supervisedModeEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(
                                if (settings.supervisionPending) R.string.settings_supervision_pending
                                else R.string.settings_supervision_active
                            ),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            stringResource(
                                if (settings.supervisionPending) R.string.settings_supervision_pending_subtitle
                                else R.string.settings_supervision_active_subtitle
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
                CardDivider()
                SettingsRow(
                    title = stringResource(R.string.settings_disable_supervised),
                    destructive = true,
                    onClick = { showDisableSupervisedConfirm = true }
                )
                // Progress of the disable request the supervisor must answer. Only an
                // active (accepted) supervision goes through it; a pending request can
                // be cancelled locally, so no state row is shown then.
                if (!settings.supervisionPending) {
                    CardDivider()
                    when (val st = disableState) {
                        is com.locapeer.supervised.SupervisedModeManager.DisableState.Requesting -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    stringResource(R.string.settings_disable_waiting),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                TextButton(onClick = { vm.cancelDisableRequest() }) {
                                    Text(stringResource(R.string.settings_disable_cancel))
                                }
                            }
                        }
                        com.locapeer.supervised.SupervisedModeManager.DisableState.Denied -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    stringResource(R.string.settings_disable_denied),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(onClick = { showDisableSupervisedConfirm = true }) {
                                    Text(stringResource(R.string.common_try_again))
                                }
                            }
                        }
                        com.locapeer.supervised.SupervisedModeManager.DisableState.TimedOut -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    stringResource(R.string.settings_disable_timed_out),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(onClick = { showDisableSupervisedConfirm = true }) {
                                    Text(stringResource(R.string.common_try_again))
                                }
                            }
                        }
                        com.locapeer.supervised.SupervisedModeManager.DisableState.Idle -> {}
                    }
                }
            } else {
                SwitchRow(
                    title = stringResource(R.string.settings_supervised_mode),
                    subtitle = stringResource(R.string.settings_supervised_mode_subtitle),
                    checked = false,
                    onCheckedChange = { if (it) showSupervisedSetup = true }
                )
            }
        }

        SettingsCard(
            headerIcon = Icons.Default.DeleteForever,
            headerTitle = stringResource(R.string.settings_erase_identity_card)
        ) {
            SettingsRow(
                title = stringResource(R.string.settings_erase_identity),
                subtitle = stringResource(R.string.settings_erase_identity_subtitle),
                destructive = true,
                onClick = { if (!erasingAllData) showEraseIdentityWarning = true }
            )
        }
    }

    if (showEraseIdentityWarning) {
        AlertDialog(
            onDismissRequest = { if (!erasingAllData) showEraseIdentityWarning = false },
            title = { Text(stringResource(R.string.settings_erase_identity_title)) },
            text = { Text(stringResource(R.string.settings_erase_identity_message)) },
            confirmButton = {
                TextButton(
                    enabled = !erasingAllData,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showEraseIdentityWarning = false
                        showEraseIdentityFinalConfirm = true
                    }
                ) { Text(stringResource(R.string.common_continue)) }
            },
            dismissButton = {
                TextButton(enabled = !erasingAllData, onClick = { showEraseIdentityWarning = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showEraseIdentityFinalConfirm) {
        AlertDialog(
            onDismissRequest = { if (!erasingAllData) showEraseIdentityFinalConfirm = false },
            title = { Text(stringResource(R.string.settings_erase_identity_final_title)) },
            text = { Text(stringResource(R.string.settings_erase_identity_final_message)) },
            confirmButton = {
                TextButton(
                    enabled = !erasingAllData,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { vm.deleteIdentityAndEraseAllData() }
                ) { Text(stringResource(R.string.settings_erase_identity_confirm)) }
            },
            dismissButton = {
                TextButton(enabled = !erasingAllData, onClick = { showEraseIdentityFinalConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showSupervisedSetup) {
        SupervisedModeSetupDialog(
            peers = peers,
            onConfirm = { supervisorPubkey -> vm.enableSupervisedMode(supervisorPubkey); showSupervisedSetup = false },
            onDismiss = { showSupervisedSetup = false }
        )
    }

    if (showDisableSupervisedConfirm) {
        AlertDialog(
            onDismissRequest = { showDisableSupervisedConfirm = false },
            title = { Text(stringResource(R.string.settings_disable_supervised_title)) },
            text = { Text(stringResource(R.string.settings_disable_supervised_message)) },
            confirmButton = {
                TextButton(onClick = { vm.disableSupervisedMode(); showDisableSupervisedConfirm = false }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.common_disable)) }
            },
            dismissButton = { TextButton(onClick = { showDisableSupervisedConfirm = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    if (showLockTimeoutDialog) {
        val timeoutOptions = listOf(
            ChoiceOption(0, stringResource(R.string.settings_app_lock_timeout_immediate)),
            ChoiceOption(30, stringResource(R.string.settings_app_lock_timeout_30s)),
            ChoiceOption(60, stringResource(R.string.settings_app_lock_timeout_1m)),
            ChoiceOption(300, stringResource(R.string.settings_app_lock_timeout_5m)),
        )
        SingleChoiceDialog(
            title = stringResource(R.string.settings_app_lock_timeout),
            options = timeoutOptions,
            isSelected = { it == settings.appLockTimeoutSeconds },
            onSelected = { vm.setAppLockTimeoutSeconds(it); showLockTimeoutDialog = false },
            onDismiss = { showLockTimeoutDialog = false }
        )
    }
}

@Composable
private fun SupervisedModeSetupDialog(peers: List<PeerEntity>, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var selectedPubkey by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_enable_supervised_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    stringResource(R.string.settings_enable_supervised_message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.settings_enable_supervised_lockout_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                if (peers.isEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.settings_no_peers_found), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                } else {
                    Spacer(Modifier.height(12.dp))
                    peers.forEach { peer ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedPubkey = peer.publicKeyHex }
                                .padding(vertical = 8.dp)
                        ) {
                            RadioButton(selected = selectedPubkey == peer.publicKeyHex, onClick = { selectedPubkey = peer.publicKeyHex })
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(peer.displayName, style = MaterialTheme.typography.bodyLarge)
                                Text(peer.publicKeyHex.take(16) + "…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(selectedPubkey) }, enabled = selectedPubkey.isNotEmpty()) { Text(stringResource(R.string.common_enable)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

// ─── Map ──────────────────────────────────────────────────────────────────────

@Composable
fun MapSettingsScreen(
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()

    var showMapStartingPointDialog by remember { mutableStateOf(false) }
    var showFixedLocationPicker by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_map), onNavigateBack) {
        val startingPointLabel = when (settings.mapStartingPoint) {
            "OWN_PIN" -> stringResource(R.string.settings_map_current_location)
            "FIT_ALL" -> stringResource(R.string.settings_map_all_contacts)
            "FIXED_LOCATION" -> stringResource(R.string.settings_map_fixed_location)
            else -> stringResource(R.string.settings_map_last_position)
        }
        SettingsCard(
            headerIcon = Icons.Default.Map,
            headerTitle = stringResource(R.string.settings_section_map)
        ) {
            SettingsRow(
                title = stringResource(R.string.settings_starting_point),
                value = startingPointLabel,
                onClick = { showMapStartingPointDialog = true }
            )
            if (settings.mapStartingPoint == "FIXED_LOCATION") {
                val hasFixed = settings.mapFixedLat != 0.0 || settings.mapFixedLng != 0.0
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        if (hasFixed) "%.5f, %.5f".format(settings.mapFixedLat, settings.mapFixedLng)
                        else stringResource(R.string.settings_no_location_set),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = { showFixedLocationPicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Map, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.settings_pick_location_on_map))
                    }
                }
            }
            CardDivider()
            // Local state committed when the drag ends, like the other sliders on these screens:
            // writing the setting straight from onValueChange rewrote DataStore on every frame.
            var zoom by remember(settings.mapStartZoom) { mutableFloatStateOf(settings.mapStartZoom.toFloat()) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.settings_default_zoom_level), style = MaterialTheme.typography.bodyLarge)
                    Text(zoom.toInt().toString(), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                }
                AppSlider(
                    value = zoom,
                    onValueChange = { zoom = it },
                    onValueChangeFinished = { vm.setMapStartZoom(zoom.toDouble()) },
                    valueRange = 3f..18f,
                    steps = 14,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            CardDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(stringResource(R.string.settings_map_pin_colour), style = MaterialTheme.typography.bodyLarge)
                PIN_COLOR_OPTIONS.chunked(6).forEach { rowColors ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        rowColors.forEach { hex ->
                            val color = Color(hex.toColorInt())
                            val isSelected = hex == settings.pinColor
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(color)
                                    .clickable { vm.setPinColor(hex) },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isSelected) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_lookup_addresses),
                subtitle = stringResource(R.string.settings_lookup_addresses_subtitle),
                checked = settings.reverseGeocodingEnabled,
                onCheckedChange = { vm.setReverseGeocodingEnabled(it) }
            )
        }
    }

    if (showMapStartingPointDialog) {
        val options = listOf(
            ChoiceOption("RESTORE_LAST", stringResource(R.string.settings_map_last_position)),
            ChoiceOption("OWN_PIN", stringResource(R.string.settings_map_current_location)),
            ChoiceOption("FIT_ALL", stringResource(R.string.settings_map_all_contacts)),
            ChoiceOption("FIXED_LOCATION", stringResource(R.string.settings_map_fixed_location))
        )
        SingleChoiceDialog(
            title = stringResource(R.string.settings_map_starting_point_title),
            options = options,
            isSelected = { it == settings.mapStartingPoint },
            onSelected = { vm.setMapStartingPoint(it); showMapStartingPointDialog = false },
            onDismiss = { showMapStartingPointDialog = false }
        )
    }

    if (showFixedLocationPicker) {
        MapLocationPicker(
            initialLat = settings.mapFixedLat,
            initialLng = settings.mapFixedLng,
            onLocationSelected = { lat, lng ->
                vm.setMapFixedLocation(lat, lng)
                showFixedLocationPicker = false
            },
            onDismiss = { showFixedLocationPicker = false }
        )
    }
}

private val PIN_COLOR_OPTIONS = listOf(
    "#E53935", "#F57C00", "#F9A825", "#388E3C",
    "#00897B", "#0097A7", "#1976D2", "#303F9F",
    "#7B1FA2", "#C2185B", "#5D4037", "#455A64"
)

/**
 * A labelled 0-500 m slider used for the distance/accuracy filters. Shows "Off" at 0 and the
 * unit-aware distance otherwise, and only commits on release so the setting isn't rewritten on
 * every drag frame.
 */
@Composable
private fun MetresFilterSliderRow(
    title: String,
    subtitle: String,
    valueMeters: Int,
    onCommit: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        var value by remember(valueMeters) { mutableFloatStateOf(valueMeters.toFloat()) }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (value.roundToInt() == 0) stringResource(R.string.common_off)
                else com.locapeer.util.DisplayFormat.distanceValue(value.roundToInt().toDouble()),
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

@Composable
private fun IntervalSlider(label: String, value: Int, range: ClosedFloatingPointRange<Float>, steps: Int, onChanged: (Int) -> Unit) {
    var sliderValue by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.settings_minutes_short, sliderValue.roundToInt()), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        }
        AppSlider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = { onChanged(sliderValue.roundToInt()) },
            valueRange = range,
            steps = steps,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

// ─── Units & Display ──────────────────────────────────────────────────────────

@Composable
fun UnitsDisplaySettingsScreen(
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()

    var showSpeedUnitDialog by remember { mutableStateOf(false) }
    var showElevationUnitDialog by remember { mutableStateOf(false) }
    var showDistanceUnitDialog by remember { mutableStateOf(false) }
    var showTimeFormatDialog by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_units_display), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.Straighten,
            headerTitle = stringResource(R.string.settings_section_units_display)
        ) {
            SettingsRow(
                title = stringResource(R.string.settings_speed_units),
                value = if (settings.useImperialSpeed) stringResource(R.string.settings_speed_imperial) else stringResource(R.string.settings_speed_metric),
                onClick = { showSpeedUnitDialog = true }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_elevation_units),
                value = if (settings.useImperialElevation) stringResource(R.string.settings_elevation_imperial) else stringResource(R.string.settings_elevation_metric),
                onClick = { showElevationUnitDialog = true }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_distance_units),
                value = if (settings.useImperialDistance) stringResource(R.string.settings_distance_imperial) else stringResource(R.string.settings_distance_metric),
                onClick = { showDistanceUnitDialog = true }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_time_format),
                value = if (settings.use24HourTime) stringResource(R.string.settings_time_24h) else stringResource(R.string.settings_time_12h),
                onClick = { showTimeFormatDialog = true }
            )
        }
    }

    if (showSpeedUnitDialog) {
        UnitSelectionDialog(
            title = stringResource(R.string.settings_speed_units),
            options = listOf(ChoiceOption(false, stringResource(R.string.settings_speed_metric)), ChoiceOption(true, stringResource(R.string.settings_speed_imperial))),
            current = settings.useImperialSpeed,
            onSelected = { vm.setUseImperialSpeed(it); showSpeedUnitDialog = false },
            onDismiss = { showSpeedUnitDialog = false }
        )
    }
    if (showElevationUnitDialog) {
        UnitSelectionDialog(
            title = stringResource(R.string.settings_elevation_units),
            options = listOf(ChoiceOption(false, stringResource(R.string.settings_elevation_metric)), ChoiceOption(true, stringResource(R.string.settings_elevation_imperial))),
            current = settings.useImperialElevation,
            onSelected = { vm.setUseImperialElevation(it); showElevationUnitDialog = false },
            onDismiss = { showElevationUnitDialog = false }
        )
    }
    if (showDistanceUnitDialog) {
        UnitSelectionDialog(
            title = stringResource(R.string.settings_distance_units),
            options = listOf(ChoiceOption(false, stringResource(R.string.settings_distance_metric)), ChoiceOption(true, stringResource(R.string.settings_distance_imperial))),
            current = settings.useImperialDistance,
            onSelected = { vm.setUseImperialDistance(it); showDistanceUnitDialog = false },
            onDismiss = { showDistanceUnitDialog = false }
        )
    }
    if (showTimeFormatDialog) {
        UnitSelectionDialog(
            title = stringResource(R.string.settings_time_format),
            options = listOf(ChoiceOption(false, stringResource(R.string.settings_time_12h)), ChoiceOption(true, stringResource(R.string.settings_time_24h))),
            current = settings.use24HourTime,
            onSelected = { vm.setUse24HourTime(it); showTimeFormatDialog = false },
            onDismiss = { showTimeFormatDialog = false }
        )
    }
}

@Composable
private fun UnitSelectionDialog(
    title: String,
    options: List<ChoiceOption<Boolean>>,
    current: Boolean,
    onSelected: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    SingleChoiceDialog(
        title = title,
        options = options,
        isSelected = { it == current },
        onSelected = onSelected,
        onDismiss = onDismiss
    )
}

// ─── Retention ────────────────────────────────────────────────────────────────

@Composable
fun RetentionSettingsScreen(
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var showClearLocationConfirm by remember { mutableStateOf(false) }
    var showClearMessageConfirm by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_retention), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.History,
            headerTitle = stringResource(R.string.settings_section_retention)
        ) {
            RetentionRow(
                title = stringResource(R.string.settings_retention_location),
                subtitle = stringResource(R.string.settings_retention_location_subtitle),
                selected = settings.localLocationRetentionDays,
                onSelected = { vm.setLocalLocationRetentionDays(it) },
                purgeLabel = stringResource(R.string.settings_clear_all_location),
                onPurge = { showClearLocationConfirm = true }
            )
            CardDivider()
            RetentionRow(
                title = stringResource(R.string.settings_retention_messages),
                subtitle = stringResource(R.string.settings_retention_messages_subtitle),
                selected = settings.localMessageRetentionDays,
                onSelected = { vm.setLocalMessageRetentionDays(it) },
                purgeLabel = stringResource(R.string.settings_clear_all_messages),
                onPurge = { showClearMessageConfirm = true }
            )
        }
    }

    if (showClearLocationConfirm) {
        AlertDialog(
            onDismissRequest = { showClearLocationConfirm = false },
            title = { Text(stringResource(R.string.settings_clear_location_title)) },
            text = { Text(stringResource(R.string.settings_clear_location_message)) },
            confirmButton = {
                TextButton(onClick = { vm.clearLocationHistory(); showClearLocationConfirm = false }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { showClearLocationConfirm = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    if (showClearMessageConfirm) {
        AlertDialog(
            onDismissRequest = { showClearMessageConfirm = false },
            title = { Text(stringResource(R.string.settings_clear_messages_title)) },
            text = { Text(stringResource(R.string.settings_clear_messages_message)) },
            confirmButton = {
                TextButton(onClick = { vm.clearMessageHistory(); showClearMessageConfirm = false }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { showClearMessageConfirm = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
}

// ─── Language ────────────────────────────────────────────────────────────────

@Composable
fun LanguageSettingsScreen(
    onNavigateBack: () -> Unit,
) {
    var showLanguageDialog by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_language), onNavigateBack) {
        val currentLanguage = AppLanguage.current()
        SettingsCard(
            headerIcon = Icons.Default.Translate,
            headerTitle = stringResource(R.string.settings_section_language)
        ) {
            SettingsRow(
                title = stringResource(R.string.settings_language),
                value = currentLanguage.nativeName ?: stringResource(R.string.settings_language_system),
                onClick = { showLanguageDialog = true }
            )
        }
    }

    if (showLanguageDialog) {
        val current = AppLanguage.current()
        val options = AppLanguage.entries.map { ChoiceOption(it, it.nativeName ?: stringResource(R.string.settings_language_system)) }
        SingleChoiceDialog(
            title = stringResource(R.string.settings_language_title),
            options = options,
            isSelected = { current == it },
            onSelected = { AppLanguage.apply(it); showLanguageDialog = false },
            onDismiss = { showLanguageDialog = false }
        )
    }
}

// ─── Appearance ───────────────────────────────────────────────────────────────

@Composable
fun AppearanceSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToCustomizeNav: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()

    var showThemeDialog by remember { mutableStateOf(false) }
    var showStartPageDialog by remember { mutableStateOf(false) }
    var showBubbleColorDialog by remember { mutableStateOf(false) }

    SettingsSubScreen(stringResource(R.string.settings_section_appearance), onNavigateBack) {
        val currentThemeLabel = when (settings.themeMode) {
            "LIGHT" -> stringResource(R.string.settings_theme_light)
            "DARK" -> stringResource(R.string.settings_theme_dark)
            else -> stringResource(R.string.settings_theme_system)
        }
        val currentBubbleColorLabel = when (settings.bubbleColor) {
            "BLUE" -> stringResource(R.string.settings_bubble_color_blue)
            "GREEN" -> stringResource(R.string.settings_bubble_color_green)
            "PURPLE" -> stringResource(R.string.settings_bubble_color_purple)
            "ORANGE" -> stringResource(R.string.settings_bubble_color_orange)
            "PINK" -> stringResource(R.string.settings_bubble_color_pink)
            else -> stringResource(R.string.settings_bubble_color_default)
        }
        SettingsCard(
            headerIcon = Icons.Default.Palette,
            headerTitle = stringResource(R.string.settings_section_appearance)
        ) {
            SettingsRow(
                title = stringResource(R.string.settings_theme_mode),
                value = currentThemeLabel,
                onClick = { showThemeDialog = true }
            )
            CardDivider()
            SwitchRow(
                title = stringResource(R.string.settings_dynamic_color),
                subtitle = stringResource(R.string.settings_dynamic_color_subtitle),
                checked = settings.useDynamicColor,
                onCheckedChange = { vm.setUseDynamicColor(it) }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_bubble_color),
                value = currentBubbleColorLabel,
                onClick = { showBubbleColorDialog = true }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_customize_nav),
                subtitle = stringResource(R.string.settings_customize_nav_subtitle),
                onClick = onNavigateToCustomizeNav
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_start_page),
                value = navTabLabel(settings.startRoute),
                onClick = { showStartPageDialog = true }
            )
        }
    }

    if (showThemeDialog) {
        val themeOptions = listOf(
            ChoiceOption(ThemeMode.SYSTEM, stringResource(R.string.settings_theme_system)),
            ChoiceOption(ThemeMode.LIGHT, stringResource(R.string.settings_theme_light)),
            ChoiceOption(ThemeMode.DARK, stringResource(R.string.settings_theme_dark)),
        )
        SingleChoiceDialog(
            title = stringResource(R.string.settings_theme_mode),
            options = themeOptions,
            isSelected = { settings.themeMode == it.name },
            onSelected = { vm.setThemeMode(it); showThemeDialog = false },
            onDismiss = { showThemeDialog = false }
        )
    }

    if (showBubbleColorDialog) {
        val options = listOf(
            ChoiceOption("DEFAULT", stringResource(R.string.settings_bubble_color_default)),
            ChoiceOption("BLUE", stringResource(R.string.settings_bubble_color_blue)),
            ChoiceOption("GREEN", stringResource(R.string.settings_bubble_color_green)),
            ChoiceOption("PURPLE", stringResource(R.string.settings_bubble_color_purple)),
            ChoiceOption("ORANGE", stringResource(R.string.settings_bubble_color_orange)),
            ChoiceOption("PINK", stringResource(R.string.settings_bubble_color_pink)),
        )
        SingleChoiceDialog(
            title = stringResource(R.string.settings_bubble_color),
            options = options,
            isSelected = { settings.bubbleColor == it },
            onSelected = { vm.setBubbleColor(it); showBubbleColorDialog = false },
            onDismiss = { showBubbleColorDialog = false }
        )
    }

    if (showStartPageDialog) {
        val options = settings.navTabIds.map { ChoiceOption(it, navTabLabel(it)) }
        SingleChoiceDialog(
            title = stringResource(R.string.settings_start_page),
            options = options,
            isSelected = { settings.startRoute == it },
            onSelected = { vm.setStartRoute(it); showStartPageDialog = false },
            onDismiss = { showStartPageDialog = false }
        )
    }
}

// ─── Connection ────────────────────────────────────────────────────────────────

@Composable
fun ConnectionSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToRelays: () -> Unit,
    onNavigateToQueuedMessages: () -> Unit,
    vm: QueuedMessagesViewModel = hiltViewModel(),
) {
    val pendingCount by vm.pendingCount.collectAsStateWithLifecycle()

    SettingsSubScreen(stringResource(R.string.settings_section_connection), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.Wifi,
            headerTitle = stringResource(R.string.settings_section_connection)
        ) {
            SettingsRow(
                title = stringResource(R.string.settings_relays),
                subtitle = stringResource(R.string.settings_relays_subtitle),
                onClick = onNavigateToRelays
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_queued_messages),
                subtitle = stringResource(R.string.settings_queued_messages_subtitle),
                value = if (pendingCount == 0) stringResource(R.string.settings_queued_none)
                else androidx.compose.ui.res.pluralStringResource(R.plurals.settings_queued_message_count, pendingCount, pendingCount),
                onClick = onNavigateToQueuedMessages
            )
        }
    }
}

// ─── Backup & Recovery ────────────────────────────────────────────────────────

@Composable
fun BackupSettingsScreen(
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
) {
    var showKeyDialog by remember { mutableStateOf(false) }
    var exportedKey by remember { mutableStateOf("") }
    var showExportDialog by remember { mutableStateOf(false) }
    var exportSections by remember { mutableStateOf(setOf(BackupSection.PRIVATE_KEY, BackupSection.CONTACTS, BackupSection.GEOFENCES, BackupSection.SETTINGS)) }
    // Held in a TextFieldState for the secure (obscured) password field below.
    val exportPasswordState = androidx.compose.foundation.text.input.rememberTextFieldState()
    val exportPassword = exportPasswordState.text.toString()
    val exportLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val password = exportPasswordState.text.toString()
        uri?.let { vm.exportBackup(it, exportSections, password.takeIf { p -> p.isNotBlank() }) }
        exportPasswordState.clearText()
    }
    val backupResult by vm.backupResult.collectAsStateWithLifecycle()
    val pendingRestore by vm.pendingRestore.collectAsStateWithLifecycle()
    val restorePasswordError by vm.restorePasswordError.collectAsStateWithLifecycle()
    val importLauncher = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.loadBackupForRestore(it) } }

    SettingsSubScreen(stringResource(R.string.settings_section_backup_keys), onNavigateBack) {
        SettingsCard(
            headerIcon = Icons.Default.VpnKey,
            headerTitle = stringResource(R.string.settings_section_backup_keys)
        ) {
            backupResult?.let { result ->
                Text(
                    result.message,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (result.isError) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary
                )
                CardDivider()
            }
            SettingsRow(
                title = stringResource(R.string.settings_export_backup),
                subtitle = stringResource(R.string.settings_export_backup_subtitle),
                onClick = { showExportDialog = true; vm.clearBackupResult() }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_import_backup),
                subtitle = stringResource(R.string.settings_import_backup_subtitle),
                onClick = { importLauncher.launch(arrayOf("application/json", "*/*")); vm.clearBackupResult() }
            )
            CardDivider()
            SettingsRow(
                title = stringResource(R.string.settings_view_private_key),
                subtitle = stringResource(R.string.settings_view_private_key_subtitle),
                onClick = { vm.exportPrivateKey { key -> exportedKey = key; showKeyDialog = true } }
            )
        }
    }

    if (showKeyDialog) {
        AlertDialog(
            onDismissRequest = { showKeyDialog = false },
            title = { Text(stringResource(R.string.settings_private_key_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.settings_private_key_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(exportedKey, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showKeyDialog = false }) { Text(stringResource(R.string.common_done)) } }
        )
    }

    pendingRestore?.let { restore ->
        if (restore.requiresPassword) {
            val passwordState = androidx.compose.foundation.text.input.rememberTextFieldState()
            val passwordInput = passwordState.text.toString()
            AlertDialog(
                onDismissRequest = { vm.dismissPendingRestore() },
                title = { Text(stringResource(R.string.settings_encrypted_backup_title)) },
                text = {
                    Column {
                        Text(stringResource(R.string.settings_encrypted_backup_message), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(16.dp))
                        OutlinedSecureTextField(
                            state = passwordState,
                            label = { Text(stringResource(R.string.common_password)) },
                            isError = restorePasswordError != null,
                            supportingText = restorePasswordError?.let { { Text(it) } },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { vm.decryptBackupForRestore(passwordInput) },
                        enabled = passwordInput.isNotBlank()
                    ) { Text(stringResource(R.string.common_unlock)) }
                },
                dismissButton = {
                    TextButton(onClick = { vm.dismissPendingRestore() }) { Text(stringResource(R.string.common_cancel)) }
                }
            )
            return@let
        }

        var importSections by remember(restore) { mutableStateOf(restore.availableSections) }
        AlertDialog(
            onDismissRequest = { vm.dismissPendingRestore() },
            title = { Text(stringResource(R.string.settings_select_restore_title)) },
            text = {
                Column {
                    BackupSectionItem(stringResource(R.string.backup_section_private_key), BackupSection.PRIVATE_KEY, importSections, restore.availableSections) { importSections = it }
                    BackupSectionItem(stringResource(R.string.backup_section_contacts), BackupSection.CONTACTS, importSections, restore.availableSections) { importSections = it }
                    BackupSectionItem(stringResource(R.string.backup_section_geofences), BackupSection.GEOFENCES, importSections, restore.availableSections) { importSections = it }
                    BackupSectionItem(stringResource(R.string.backup_section_settings), BackupSection.SETTINGS, importSections, restore.availableSections) { importSections = it }
                }
            },
            confirmButton = {
                Button(onClick = { vm.applyRestore(importSections) }, enabled = importSections.isNotEmpty()) { Text(stringResource(R.string.common_restore)) }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissPendingRestore() }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false; exportPasswordState.clearText() },
            title = { Text(stringResource(R.string.settings_select_export_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.settings_export_password_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    OutlinedSecureTextField(
                        state = exportPasswordState,
                        label = { Text(stringResource(R.string.settings_backup_password_optional)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(24.dp))
                    Text(stringResource(R.string.settings_select_sections), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    BackupSectionItem(stringResource(R.string.backup_section_private_key), BackupSection.PRIVATE_KEY, exportSections, BackupSection.entries.toSet()) { exportSections = it }
                    // Exporting the private key without a password would write it in plaintext;
                    // warn inline and disable the confirm button below until one is set.
                    if (BackupSection.PRIVATE_KEY in exportSections && exportPassword.isBlank()) {
                        Text(
                            stringResource(R.string.backup_key_needs_password),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    BackupSectionItem(stringResource(R.string.backup_section_contacts), BackupSection.CONTACTS, exportSections, BackupSection.entries.toSet()) { exportSections = it }
                    BackupSectionItem(stringResource(R.string.backup_section_geofences), BackupSection.GEOFENCES, exportSections, BackupSection.entries.toSet()) { exportSections = it }
                    BackupSectionItem(stringResource(R.string.backup_section_settings), BackupSection.SETTINGS, exportSections, BackupSection.entries.toSet()) { exportSections = it }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showExportDialog = false
                        exportLauncher.launch("locapeer-backup.json")
                    },
                    enabled = exportSections.isNotEmpty() &&
                        (BackupSection.PRIVATE_KEY !in exportSections || exportPassword.isNotBlank())
                ) { Text(stringResource(R.string.settings_choose_file_location)) }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false; exportPasswordState.clearText() }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@Composable
private fun BackupSectionItem(
    label: String,
    section: BackupSection,
    selected: Set<BackupSection>,
    available: Set<BackupSection>,
    onToggle: (Set<BackupSection>) -> Unit
) {
    val enabled = section in available
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                onToggle(if (section in selected) selected - section else selected + section)
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = section in selected,
            onCheckedChange = { checked ->
                onToggle(if (checked) selected + section else selected - section)
            },
            enabled = enabled
        )
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            )
            if (!enabled) {
                Text(
                    stringResource(R.string.settings_not_in_backup),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Offers the Activity Recognition permission while it is missing. With it, the motion sensors
 * notice the user setting off or getting into a vehicle, so location is checked far less often
 * while still or on foot. Hidden once granted. Tapping asks for the permission, or opens the
 * app's system settings once the system no longer prompts.
 */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.Q)
@OptIn(com.google.accompanist.permissions.ExperimentalPermissionsApi::class)
@Composable
private fun MotionDetectionBatteryRow() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val permission = com.google.accompanist.permissions.rememberPermissionState(
        android.Manifest.permission.ACTIVITY_RECOGNITION
    )
    // A grant made here must reach a running heartbeat service at once (see PermissionsScreen).
    LaunchedEffect(permission.status.isGranted) {
        if (permission.status.isGranted) {
            com.locapeer.beacon.HeartbeatService.requestActivityRecognitionRefresh(context)
        }
    }
    if (permission.status.isGranted) return
    var asked by remember { mutableStateOf(false) }
    CardDivider()
    SettingsRow(
        title = stringResource(R.string.settings_motion_battery_title),
        subtitle = stringResource(R.string.settings_motion_battery_subtitle),
        onClick = {
            if (asked && !permission.status.shouldShowRationale) {
                com.locapeer.onboarding.PermissionManager.openAppDetailsSettings(context)
            } else {
                asked = true
                permission.launchPermissionRequest()
            }
        }
    )
}

package com.locapeer.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import com.locapeer.map.pinSymbol
import com.locapeer.ui.components.readableOn
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.locapeer.R
import com.locapeer.supervised.SupervisionGate
import com.locapeer.ui.Screen
import com.locapeer.ui.components.CardDivider
import com.locapeer.ui.components.rememberCountdownSeconds
import com.locapeer.ui.components.CategoryRow

/**
 * Settings landing page. Rather than one long scroll of every control, this shows the profile
 * header, any active temporary shares, and a list of category rows that each open a focused
 * sub-screen (see SettingsSectionScreens.kt). This keeps the top level short and scannable.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateToPeerSharing: (peerId: String, peerName: String) -> Unit = { _, _ -> },
    onNavigateToAbout: () -> Unit = {},
    onNavigateToSupport: () -> Unit = {},
    onNavigateToLocation: () -> Unit = {},
    onNavigateToLocationHistory: (pubkeyHex: String) -> Unit = {},
    onNavigateToGeofences: () -> Unit = {},
    onNavigateToPrivacy: () -> Unit = {},
    onNavigateToNotifications: () -> Unit = {},
    onNavigateToSecurity: () -> Unit = {},
    onNavigateToMap: () -> Unit = {},
    onNavigateToUnits: () -> Unit = {},
    onNavigateToRetention: () -> Unit = {},
    onNavigateToAppearance: () -> Unit = {},
    onNavigateToLanguage: () -> Unit = {},
    onNavigateToConnection: () -> Unit = {},
    onNavigateToBackup: () -> Unit = {},
    /** The route of the section that is open beside this list. */
    openRoute: String? = null,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val publicKeyHex by vm.publicKeyHex.collectAsStateWithLifecycle()
    val profileQr by vm.profileQr.collectAsStateWithLifecycle()
    val activeTempShares by vm.activeTempShares.collectAsStateWithLifecycle()

    if (!settingsAccessGranted(vm)) return

    var showNameDialog by remember { mutableStateOf(false) }
    var nameInput by remember(settings.displayName) { mutableStateOf(settings.displayName) }
    var showProfileQr by remember { mutableStateOf(false) }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.settings_title)) }, colors = locaPeerTopAppBarColors()) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {

            // ── Profile ───────────────────────────────────────────────────────
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val avatarColor = if (settings.pinColor.isNotEmpty())
                        Color(settings.pinColor.toColorInt())
                    else MaterialTheme.colorScheme.primaryContainer
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(avatarColor),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            remember(settings.displayName, settings.pinEmoji) { pinSymbol(settings.displayName, settings.pinEmoji) },
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (settings.pinColor.isNotEmpty()) readableOn(avatarColor)
                            else MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            settings.displayName.ifBlank { stringResource(R.string.settings_no_name_set) },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (publicKeyHex.isNotEmpty()) {
                            val context = androidx.compose.ui.platform.LocalContext.current
                            val copiedMessage = stringResource(R.string.onboarding_backup_copied)
                            // Tap to copy the full key, e.g. for a private relay's allowlist
                            // (NIP-42). The public key is not secret, so a plain clip is fine.
                            Text(
                                publicKeyHex.take(16) + "…",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.clickable {
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                    clipboard.setPrimaryClip(
                                        android.content.ClipData.newPlainText("LocaPeer public key", publicKeyHex)
                                    )
                                    android.widget.Toast.makeText(
                                        context, copiedMessage, android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { nameInput = settings.displayName; showNameDialog = true }) {
                            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_edit_name))
                        }
                        OutlinedButton(onClick = { showProfileQr = true }) {
                            Icon(Icons.Default.QrCode, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_my_qr))
                        }
                    }
                }
            }

            // ── Active Temporary Shares ────────────────────────────────────────
            if (activeTempShares.isNotEmpty()) {
                item {
                    // One shared clock for the whole card instead of a per-share ticker,
                    // so N active shares don't spawn N coroutines all updating every second.
                    val nowSec = rememberCountdownSeconds(
                        activeTempShares.maxOfOrNull { (_, config) -> config.temporaryShareEndsAtEpochSeconds ?: 0L }
                    )
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    ) {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Default.Timelapse,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    stringResource(R.string.settings_temporary_location_share),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            activeTempShares.forEachIndexed { index, (peer, config) ->
                                val endsAt = config.temporaryShareEndsAtEpochSeconds ?: 0L
                                if (index > 0) CardDivider()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onNavigateToPeerSharing(peer.deviceId, peer.displayName) }
                                        .padding(horizontal = 20.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            peer.displayName,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                        )
                                        Text(
                                            stringResource(
                                                R.string.peer_temp_share_active_time_left,
                                                peer.displayName,
                                                com.locapeer.util.DisplayFormat.humanizeRemaining(endsAt - nowSec)
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    IconButton(onClick = { vm.stopTemporaryShare(peer.deviceId) }) {
                                        Icon(
                                            Icons.Default.Stop,
                                            contentDescription = stringResource(R.string.peer_temp_share_stop),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── Category list ──────────────────────────────────────────────────
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                ) {
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        CategoryRow(
                            icon = Icons.Default.LocationOn,
                            title = stringResource(R.string.settings_section_location),
                            subtitle = stringResource(R.string.settings_category_location_subtitle),
                            isOpen = openRoute == "settings/location",
                            onClick = onNavigateToLocation
                        )
                        CardDivider()
                        // Redundant while History has its own bottom-nav tab; only offered as a
                        // fallback when the user has hidden that tab.
                        if (Screen.History.route !in settings.navTabIds) {
                            CategoryRow(
                                icon = Icons.Default.Timeline,
                                title = stringResource(R.string.settings_my_location_history),
                                subtitle = stringResource(R.string.settings_my_location_history_subtitle),
                                isOpen = openRoute == "history-report",
                                onClick = { if (publicKeyHex.isNotBlank()) onNavigateToLocationHistory(publicKeyHex) }
                            )
                            CardDivider()
                        }
                        CategoryRow(
                            icon = Icons.Default.Fence,
                            title = stringResource(R.string.settings_geofences),
                            subtitle = stringResource(R.string.settings_geofences_subtitle),
                            isOpen = openRoute == "geofences",
                            onClick = onNavigateToGeofences
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.PrivacyTip,
                            title = stringResource(R.string.settings_section_privacy),
                            subtitle = stringResource(R.string.settings_category_privacy_subtitle),
                            isOpen = openRoute == "settings/privacy",
                            onClick = onNavigateToPrivacy
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Notifications,
                            title = stringResource(R.string.settings_notifications_title),
                            subtitle = stringResource(R.string.settings_category_notifications_subtitle),
                            isOpen = openRoute == "settings/notifications",
                            onClick = onNavigateToNotifications
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Map,
                            title = stringResource(R.string.settings_section_map),
                            subtitle = stringResource(R.string.settings_category_map_subtitle),
                            isOpen = openRoute == "settings/map",
                            onClick = onNavigateToMap
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Shield,
                            title = stringResource(R.string.settings_section_security),
                            subtitle = stringResource(R.string.settings_category_security_subtitle),
                            isOpen = openRoute == "settings/security",
                            onClick = onNavigateToSecurity
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Palette,
                            title = stringResource(R.string.settings_section_appearance),
                            subtitle = stringResource(R.string.settings_category_appearance_subtitle),
                            isOpen = openRoute == "settings/appearance",
                            onClick = onNavigateToAppearance
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Translate,
                            title = stringResource(R.string.settings_section_language),
                            subtitle = stringResource(R.string.settings_category_language_subtitle),
                            isOpen = openRoute == "settings/language",
                            onClick = onNavigateToLanguage
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Straighten,
                            title = stringResource(R.string.settings_section_units_display),
                            subtitle = stringResource(R.string.settings_category_units_subtitle),
                            isOpen = openRoute == "settings/units",
                            onClick = onNavigateToUnits
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Wifi,
                            title = stringResource(R.string.settings_section_connection),
                            subtitle = stringResource(R.string.settings_category_connection_subtitle),
                            isOpen = openRoute == "settings/connection",
                            onClick = onNavigateToConnection
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.History,
                            title = stringResource(R.string.settings_section_retention),
                            subtitle = stringResource(R.string.settings_category_retention_subtitle),
                            isOpen = openRoute == "settings/retention",
                            onClick = onNavigateToRetention
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.VpnKey,
                            title = stringResource(R.string.settings_section_backup_keys),
                            subtitle = stringResource(R.string.settings_category_backup_subtitle),
                            isOpen = openRoute == "settings/backup",
                            onClick = onNavigateToBackup
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Favorite,
                            title = stringResource(R.string.support_title),
                            subtitle = stringResource(R.string.support_subtitle),
                            isOpen = openRoute == "support",
                            onClick = onNavigateToSupport
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Info,
                            title = stringResource(R.string.settings_about_locapeer),
                            subtitle = stringResource(R.string.settings_about_subtitle),
                            isOpen = openRoute == "about",
                            onClick = onNavigateToAbout
                        )
                    }
                }
            }
        }
    }

    if (showNameDialog) {
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            title = { Text(stringResource(R.string.settings_edit_display_name)) },
            text = {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text(stringResource(R.string.settings_display_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { vm.updateDisplayName(nameInput); showNameDialog = false },
                    enabled = nameInput.isNotBlank()
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = { TextButton(onClick = { showNameDialog = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    if (showProfileQr) {
        AlertDialog(
            onDismissRequest = { showProfileQr = false },
            title = { Text(stringResource(R.string.settings_my_invite_qr)) },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        stringResource(R.string.settings_invite_qr_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    profileQr?.let { bmp ->
                        Image(bitmap = bmp.asImageBitmap(), contentDescription = stringResource(R.string.settings_invite_qr_cd), modifier = Modifier.size(220.dp))
                    } ?: CircularProgressIndicator()
                }
            },
            confirmButton = { TextButton(onClick = { showProfileQr = false }) { Text(stringResource(R.string.common_done)) } }
        )
    }
}

/** An in-memory approval shared only within the current Settings navigation session. */
internal class SettingsAccessSession {
    var unlocked by mutableStateOf(false)
}

internal val LocalSettingsAccessSession = staticCompositionLocalOf<SettingsAccessSession?> { null }

/**
 * [content] behind the same lock as the settings screens, for the screens opened from them. A saved
 * back stack can bring one of those back in a new session, without the settings screen before it.
 */
@Composable
internal fun SettingsLocked(
    session: SettingsAccessSession,
    onNavigateBack: () -> Unit,
    vm: SettingsViewModel = hiltViewModel(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalSettingsAccessSession provides session) {
        if (settingsAccessGranted(vm, onNavigateBack)) content()
    }
}

@Composable
internal fun settingsAccessGranted(vm: SettingsViewModel, onNavigateBack: (() -> Unit)? = null): Boolean {
    val settings by vm.supervisionSettings.collectAsStateWithLifecycle()
    val loaded = settings
    if (loaded == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return false
    }
    val standalone = remember(loaded.supervisionActive, loaded.supervisorPubkey) { SettingsAccessSession() }
    val session = LocalSettingsAccessSession.current ?: standalone
    if (!loaded.supervisionActive || session.unlocked) return true

    val unlockState by vm.unlockState.collectAsStateWithLifecycle()
    SupervisionGate(
        unlockState = unlockState,
        onRequestAccess = vm::requestSettingsUnlock,
        onReset = vm::resetUnlockState,
        onNavigateBack = onNavigateBack,
    ) { session.unlocked = true }
    return false
}

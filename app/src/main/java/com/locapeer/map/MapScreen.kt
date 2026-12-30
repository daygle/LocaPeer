package com.locapeer.map

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.geofence.GeofenceColor
import com.locapeer.onboarding.PermissionManager
import com.locapeer.onboarding.rememberPermissionRefusal
import com.locapeer.ui.components.ContactAvatar
import com.locapeer.ui.components.RelayStatusChip
import com.locapeer.ui.components.rememberRelativeTimeClock
import com.locapeer.ui.theme.*
import com.locapeer.util.DisplayFormat
import com.locapeer.util.GeoMath
import com.locapeer.util.Geocoding
import com.locapeer.util.GeofencePolygon
import com.locapeer.util.motionLabelResource
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng

@Composable
fun MapScreen(
    onNavigateToChat: (peerId: String, peerName: String) -> Unit,
    onNavigateToHistory: (peerId: String) -> Unit = {},
    onEditGeofence: (areaId: String) -> Unit = {},
    onOpenLocationSharing: () -> Unit = {},
    vm: MapViewModel = hiltViewModel()
) {
    val uiState by vm.uiState.collectAsStateWithLifecycle()
    // Held, not read, here: the formatter reads it, so only the "last seen" labels redraw on
    // each tick instead of the whole map screen.
    val relativeTimeClock = rememberRelativeTimeClock()
    val formatLastSeen: (Long) -> String = remember(vm) {
        { millis -> vm.formatTimestamp(millis, relativeTimeClock.value) }
    }
    var selectedPin by remember { mutableStateOf<PinData?>(null) }
    // Whether the camera follows the selected contact. Selecting a pin starts following;
    // dragging the map stops it (the pin stays selected and live); tapping the pin again
    // resumes.
    var followSelected by remember { mutableStateOf(false) }
    // selectedPin is a snapshot taken at tap time; resolve it against the latest uiState so
    // the info sheet, the live request and the follow camera all track the contact's
    // current heartbeat rather than the one they had when tapped. The resolution is strict:
    // when the contact is no longer shared with us (removed, paused, sharing off) the sheet
    // closes instead of showing the position they had when they were tapped.
    val selectedPeerId = selectedPin?.peer?.deviceId
    val currentSelectedPin = selectedPeerId?.let { id -> uiState.pins.firstOrNull { it.peer.deviceId == id } }
    // Drop the selection itself so re-adding a contact cannot silently restart
    // following or a live-view request from an earlier selection.
    LaunchedEffect(selectedPeerId, currentSelectedPin != null) {
        if (selectedPeerId != null && currentSelectedPin == null && selectedPin?.peer?.deviceId == selectedPeerId) {
            selectedPin = null
            followSelected = false
        }
    }
    var showFriendList by remember { mutableStateOf(false) }
    var showSosConfirm by remember { mutableStateOf(false) }
    val isSosActive by vm.isSosActive.collectAsStateWithLifecycle()
    val isSosStarting by vm.isSosStarting.collectAsStateWithLifecycle()
    val sosTrouble by vm.sosTrouble.collectAsStateWithLifecycle()
    val hasSosContacts by vm.hasSosContacts.collectAsStateWithLifecycle()
    val userLocation by vm.userLocation.collectAsStateWithLifecycle()
    val lastMapCenter by vm.lastMapCenter.collectAsStateWithLifecycle()
    val relayStatus by vm.relayStatus.collectAsStateWithLifecycle()
    val centerOnArgs by vm.centerOnArgs.collectAsStateWithLifecycle()
    val mapSettings by vm.mapSettings.collectAsStateWithLifecycle()
    val watcherNames by vm.watcherNames.collectAsStateWithLifecycle()
    var showWatchers by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var isFollowingUser by remember { mutableStateOf(false) }
    var centerOnPin by remember { mutableStateOf<LatLng?>(null) }
    var selectedPinAddress by remember { mutableStateOf<String?>(null) }
    val systemDark = isSystemInDarkTheme()
    val isDark = mapSettings.dark ?: systemDark
    // How far down a warning reaches, from the top of the map; 0 without one.
    var warningBottom by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current

    // Sharing can be on while something it needs is missing, and the map would not show it. Read
    // again on resume: Android's own questions about these pause this screen, as its settings do.
    var warning by remember { mutableStateOf<MapWarning?>(null) }
    val sharingOn = mapSettings.sharingOn
    val alertsWithoutSharing by vm.alertsWithoutSharing.collectAsStateWithLifecycle()
    val refreshWarning = { warning = MapWarning.current(context, sharingOn, alertsWithoutSharing) }
    val locationCheckOwner = LocalLifecycleOwner.current
    // Key on context too: if LocalContext changes (e.g. Activity recreation) the effect restarts
    // with the fresh context rather than reading the state through a stale one.
    DisposableEffect(locationCheckOwner, context, sharingOn, alertsWithoutSharing) {
        refreshWarning()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshWarning()
        }
        locationCheckOwner.lifecycle.addObserver(observer)
        onDispose { locationCheckOwner.lifecycle.removeObserver(observer) }
    }
    val locationRefusal = rememberPermissionRefusal(Manifest.permission.ACCESS_FINE_LOCATION)
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.none { it } && locationRefusal.onRefused()) PermissionManager.openAppDetailsSettings(context)
        refreshWarning()
    }
    // SOS needs a location fix. Asking here stops an activate tap from doing nothing when the
    // permission was revoked after onboarding.
    val sosPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.any { it }) {
            vm.activateSos()
        } else {
            vm.onSosPermissionRefused()
            if (locationRefusal.onRefused()) PermissionManager.openAppDetailsSettings(context)
        }
    }
    val activateSos = {
        if (!vm.activateSos() && !PermissionManager.hasLocationPermission(context)) {
            locationRefusal.onAsk()
            sosPermissionLauncher.launch(PermissionManager.LOCATION_PERMISSIONS.toTypedArray())
        }
    }

    // Live updates are requested only for the contact whose pin is selected, and only while
    // the map is actually on screen (resumed): selecting a pin asks that one contact to
    // broadcast at the live cadence; deselecting, backgrounding the app or leaving the map
    // stops the requests and their live mode lapses on its own shortly after.
    val liveLifecycleOwner = LocalLifecycleOwner.current
    var mapResumed by remember { mutableStateOf(false) }
    DisposableEffect(liveLifecycleOwner) {
        mapResumed = liveLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapResumed = true
                Lifecycle.Event.ON_PAUSE -> mapResumed = false
                else -> {}
            }
        }
        liveLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            liveLifecycleOwner.lifecycle.removeObserver(observer)
            vm.stopLiveView()
        }
    }
    val selectedPubkey = currentSelectedPin?.peer?.publicKeyHex
    val liveSessionEnded by vm.liveSessionEnded.collectAsStateWithLifecycle()
    LaunchedEffect(selectedPubkey, mapResumed) {
        if (mapResumed && selectedPubkey != null) vm.startLiveView(selectedPubkey) else vm.stopLiveView()
    }

    val navPeerId by vm.navPeerId.collectAsStateWithLifecycle()
    // True when this map was opened to show something specific: a contact's pin from Contacts
    // (peerId) or a shared location from a chat (lat/lng). Latched, because the args are
    // consumed once the camera has been aimed - the Starting Point setting must not retake the
    // camera afterwards, or opening a contact's pin ends up on the user's own pin, their fixed
    // point or the last saved position instead of the contact they asked for.
    var hasExplicitTarget by remember { mutableStateOf(navPeerId != null || centerOnArgs != null) }
    LaunchedEffect(navPeerId, centerOnArgs) {
        if (navPeerId != null || centerOnArgs != null) hasExplicitTarget = true
    }
    LaunchedEffect(navPeerId, uiState.pins) {
        val id = navPeerId ?: return@LaunchedEffect
        val pin = uiState.pins.firstOrNull { it.peer.deviceId == id }
        if (pin != null) {
            selectedPin = pin
            followSelected = true
            isFollowingUser = false
            vm.consumeCenterArgs()
        }
    }

    LaunchedEffect(centerOnArgs) {
        centerOnArgs?.let {
            centerOnPin = it
            vm.consumeCenterArgs()
        }
    }

    // The address follows the contact, not the pin snapshot: keyed on the selected contact and
    // their position in steps of about 100 m. The contact id keeps a switch between two contacts
    // that stand in the same cell from leaving the first one's address on the new sheet; the cell
    // lets a moving contact's street name catch up without a geocode call for every heartbeat.
    val addressTarget = currentSelectedPin?.let { pin ->
        pin.peer.deviceId to pin.heartbeat?.let { hb -> (hb.lat * 1000).toInt() to (hb.lng * 1000).toInt() }
    }
    LaunchedEffect(addressTarget, mapSettings.reverseGeocodingEnabled) {
        selectedPinAddress = null
        if (!mapSettings.reverseGeocodingEnabled) return@LaunchedEffect
        val hb = currentSelectedPin?.heartbeat ?: return@LaunchedEffect
        selectedPinAddress = Geocoding.reverseGeocode(context, hb.lat, hb.lng)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        MainMapView(
                pins = uiState.pins,
                geofences = if (mapSettings.showGeofences) uiState.geofences else emptyList(),
                userLocation = userLocation,
                myPinColor = mapSettings.myPinColor,
                isSosActive = isSosActive,
                lastMapCenter = lastMapCenter,
                centerOnUser = isFollowingUser,
                centerOnPin = centerOnPin,
                // Keep the selected contact centred as their position updates.
                followPin = if (followSelected) currentSelectedPin?.heartbeat?.let { LatLng(it.lat, it.lng) } else null,
                isDark = isDark,
                canRotate = mapSettings.canRotate,
                tilted = mapSettings.tilted,
                onTiltedChange = vm::setMapTilted,
                controlsBelow = warningBottom,
                mapStartZoom = mapSettings.startZoom,
                mapStartingPoint = mapSettings.startingPoint,
                mapFixedLat = mapSettings.fixedLat,
                mapFixedLng = mapSettings.fixedLng,
                hasExplicitTarget = hasExplicitTarget,
                onCenteredOnPin = { centerOnPin = null; isFollowingUser = false },
                onPinTapped = { selectedPin = it; followSelected = true; isFollowingUser = false },
                onFenceTapped = onEditGeofence,
                isWatched = watcherNames.isNotEmpty(),
                onMyLocationTapped = { showWatchers = true },
                // A hand drag means the user wants to look around: stop both follow modes so
                // the next position update doesn't snap the camera back.
                onUserCameraMove = { followSelected = false; isFollowingUser = false },
                onSaveMapPosition = vm::saveMapPosition,
                context = context,
                modifier = Modifier.fillMaxSize()
            )

            // The SOS button goes below a warning, never under it, and so do the map's own controls.
            Column(Modifier.align(Alignment.TopStart).fillMaxWidth()) {
                val trouble = sosTrouble
                Box(Modifier.onSizeChanged { warningBottom = with(density) { it.height.toDp() } }) {
                    if (trouble != null) SosTroubleBanner(
                        trouble = trouble,
                        locationOff = !PermissionManager.isLocationServicesEnabled(context),
                        onTryAgain = activateSos,
                        onOpenLocationSettings = { PermissionManager.openLocationSettings(context) },
                        onGiveUp = vm::dropFailedSos
                    ) else MapWarningBanner(
                        warning = warning,
                        onFix = {
                            when (it) {
                                MapWarning.LOCATION_PERMISSION -> {
                                    locationRefusal.onAsk()
                                    locationPermissionLauncher.launch(PermissionManager.LOCATION_PERMISSIONS.toTypedArray())
                                }
                                MapWarning.LOCATION_OFF -> PermissionManager.openLocationSettings(context)
                                MapWarning.BACKGROUND_LOCATION -> PermissionManager.openAppDetailsSettings(context)
                                MapWarning.NOTIFICATIONS -> PermissionManager.openNotificationSettings(context)
                                MapWarning.ALERTS_NEED_SHARING -> onOpenLocationSharing()
                                MapWarning.BATTERY -> PermissionManager.requestBatteryOptimizationExemption(context)
                            }
                        },
                        onDismiss = { dismissed, forever ->
                            dismissed.dismiss(context, forever)
                            refreshWarning()
                        }
                    )
                }
                // An SOS that is running stays switchable off even after its last SOS contact is
                // removed (or unmarked): hiding the button then left no way to end it.
                if (hasSosContacts || isSosActive || isSosStarting) {
                    SosButton(
                        isActive = isSosActive,
                        isStarting = isSosStarting,
                        onClick = { showSosConfirm = true },
                        modifier = Modifier
                            // A warning already keeps clear of the status bar.
                            .then(if (warning != null || trouble != null) Modifier else Modifier.statusBarsPadding())
                            .padding(16.dp)
                    )
                }
            }

            // Who is watching us live: opened by tapping our own eye-badged location dot.
            // Closes itself if the last watcher leaves while it is open.
            if (showWatchers && watcherNames.isNotEmpty()) {
                AlertDialog(
                    onDismissRequest = { showWatchers = false },
                    icon = { Icon(Icons.Default.Visibility, contentDescription = null) },
                    title = { Text(stringResource(R.string.map_watching_you)) },
                    text = { Text(watcherNames.joinToString("\n")) },
                    confirmButton = {
                        TextButton(onClick = { showWatchers = false }) { Text(stringResource(R.string.common_close)) }
                    }
                )
            }
            LaunchedEffect(watcherNames.isEmpty()) {
                if (watcherNames.isEmpty()) showWatchers = false
            }

            if (showSosConfirm) {
                AlertDialog(
                    onDismissRequest = { showSosConfirm = false },
                    icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = SosRed) },
                    title = { Text(if (isSosActive) stringResource(R.string.map_sos_deactivate_title) else stringResource(R.string.map_sos_activate_title)) },
                    text = {
                        Text(
                            if (isSosActive) stringResource(R.string.map_sos_deactivate_msg) +
                                "\n\n" + stringResource(R.string.map_sos_deactivate_told)
                            else stringResource(R.string.map_sos_activate_msg)
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                showSosConfirm = false
                                if (isSosActive) {
                                    vm.deactivateSos()
                                } else {
                                    activateSos()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = SosRed)
                        ) {
                            Text(if (isSosActive) stringResource(R.string.map_deactivate) else stringResource(R.string.map_activate))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showSosConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
                    }
                )
            }

            MapButtons(controlsBelow = warningBottom) {
                FloatingActionButton(
                    onClick = { vm.setMapDark(!isDark, systemDark) },
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.shadow(4.dp, CircleShape)
                ) {
                    Icon(if (isDark) Icons.Default.LightMode else Icons.Default.DarkMode, contentDescription = stringResource(R.string.map_cd_style))
                }

                FloatingActionButton(
                    onClick = { vm.toggleGeofences() },
                    containerColor = if (mapSettings.showGeofences) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                    contentColor = if (mapSettings.showGeofences) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.shadow(4.dp, CircleShape)
                ) {
                    Icon(Icons.Default.Fence, contentDescription = if (mapSettings.showGeofences) stringResource(R.string.map_cd_hide_geofences) else stringResource(R.string.map_cd_show_geofences))
                }

                FloatingActionButton(
                    onClick = {
                        isFollowingUser = !isFollowingUser
                        // Following yourself and following a selected contact would fight
                        // over the camera; the most recent choice wins.
                        if (isFollowingUser) {
                            selectedPin = null
                            followSelected = false
                            centerOnPin = null
                        }
                    },
                    containerColor = if (isFollowingUser) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                    contentColor = if (isFollowingUser) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.shadow(4.dp, CircleShape)
                ) {
                    Icon(if (isFollowingUser) Icons.Default.MyLocation else Icons.Default.LocationSearching, contentDescription = stringResource(R.string.map_cd_follow))
                }

                FloatingActionButton(
                    onClick = { showFriendList = true },
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.shadow(4.dp, CircleShape)
                ) {
                    Icon(Icons.Default.People, contentDescription = stringResource(R.string.map_cd_friends))
                }
            }

            RelayStatusChip(
                relayStatus = relayStatus,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(start = 16.dp, bottom = mapAttributionClearance())
            )

            AnimatedVisibility(
                visible = showFriendList,
                enter = slideInHorizontally { it },
                exit = slideOutHorizontally { it },
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                FriendListPanel(
                    pins = uiState.pins,
                    myDisplayName = mapSettings.myDisplayName,
                    myPinEmoji = mapSettings.myPinEmoji,
                    userLocation = userLocation,
                    onDismiss = { showFriendList = false },
                    onLocateMe = {
                        selectedPin = null
                        followSelected = false
                        centerOnPin = null
                        isFollowingUser = true
                        showFriendList = false
                    },
                    onSelectFriend = { pin ->
                        // Pressing the contact name navigates to the contact on the map:
                        // close the panel and center the viewport on their pin. The info
                        // sheet stays reachable via the map pin tap.
                        showFriendList = false
                        pin.heartbeat?.let { hb ->
                            centerOnPin = LatLng(hb.lat, hb.lng)
                        }
                        selectedPin = pin
                        followSelected = true
                        isFollowingUser = false
                    },
                    onMessageFriend = { peerId, peerName ->
                        showFriendList = false
                        onNavigateToChat(peerId, peerName)
                    },
                    onLocateFriend = { pin ->
                        pin.heartbeat?.let { hb ->
                            centerOnPin = LatLng(hb.lat, hb.lng)
                            isFollowingUser = false
                            // Still following someone else, the camera would jump back to them at
                            // their next position.
                            if (pin.peer.deviceId != selectedPeerId) followSelected = false
                            showFriendList = false
                        }
                    },
                    formatTimestamp = formatLastSeen
                )
            }

            AnimatedVisibility(
                visible = currentSelectedPin != null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically(initialOffsetY = { it }, animationSpec = tween(280)) + fadeIn(tween(280)),
                exit = slideOutVertically(targetOffsetY = { it }, animationSpec = tween(220)) + fadeOut(tween(220))
            ) {
                currentSelectedPin?.let { pin ->
                    PinInfoSheet(
                        pin = pin,
                        address = selectedPinAddress,
                        formatTimestamp = formatLastSeen,
                        onDismiss = { selectedPin = null },
                        onMessage = {
                            selectedPin = null
                            onNavigateToChat(pin.peer.deviceId, pin.peer.displayName)
                        },
                        onViewHistory = {
                            selectedPin = null
                            onNavigateToHistory(pin.peer.deviceId)
                        },
                        isFollowing = followSelected,
                        onFollow = {
                            followSelected = true
                            isFollowingUser = false
                        },
                        liveSessionEnded = liveSessionEnded,
                        onResumeLive = { vm.resumeLiveView() }
                    )
                }
            }
        }
    }

@Composable
private fun FriendListPanel(
    pins: List<PinData>,
    myDisplayName: String,
    myPinEmoji: String,
    userLocation: LatLng?,
    onDismiss: () -> Unit,
    onLocateMe: () -> Unit,
    onSelectFriend: (PinData) -> Unit,
    onMessageFriend: (peerId: String, peerName: String) -> Unit,
    onLocateFriend: (PinData) -> Unit,
    formatTimestamp: (Long) -> String = { "" }
) {
    Surface(
        modifier = Modifier.fillMaxHeight().width(300.dp).shadow(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.tab_contacts), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            MeItem(displayName = myDisplayName, emoji = myPinEmoji, hasLocation = userLocation != null, onLocate = onLocateMe)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            if (pins.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.map_no_friends), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(pins, key = { it.peer.deviceId }) { pin ->
                        FriendItem(
                            pin = pin,
                            onClick = { onSelectFriend(pin) },
                            onMessage = { onMessageFriend(pin.peer.deviceId, pin.peer.displayName) },
                            onLocate = { onLocateFriend(pin) },
                            formatTimestamp = formatTimestamp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MeItem(displayName: String, emoji: String, hasLocation: Boolean, onLocate: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(enabled = hasLocation, onClick = onLocate).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(remember(displayName, emoji) { pinSymbol(displayName.ifBlank { "M" }, emoji) }, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(displayName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.map_you), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (hasLocation) {
            IconButton(onClick = onLocate) {
                Icon(Icons.Default.PinDrop, contentDescription = stringResource(R.string.map_cd_go_my_location), tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** The contact's circle, as on their pin: red and with their initial during an SOS. */
@Composable
private fun PinAvatar(pin: PinData, size: Dp, style: TextStyle) =
    ContactAvatar(pin.peer.displayName, if (pin.heartbeat?.isSos == true) PinStyle(SOS_PIN_COLOR) else pin.heartbeat?.pinStyle, size, style)

@Composable
private fun FriendItem(pin: PinData, onClick: () -> Unit, onMessage: () -> Unit, onLocate: () -> Unit, formatTimestamp: (Long) -> String = { "" }) {
    val hb = pin.heartbeat
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PinAvatar(pin, size = 40.dp, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(pin.peer.displayName.ifBlank { stringResource(R.string.fallback_unknown) }, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    hb?.isSos == true -> stringResource(R.string.map_sos_active)
                    pin.isOverdue -> stringResource(R.string.map_away)
                    pin.isLive -> stringResource(R.string.map_live)
                    hb != null -> motionLabel(hb.motionState)
                    else -> stringResource(R.string.map_no_location_yet)
                },
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (pin.isLive && hb?.isSos != true && !pin.isOverdue) FontWeight.Bold else FontWeight.Normal,
                color = when {
                    hb?.isSos == true -> SosRed
                    pin.isLive && !pin.isOverdue -> LiveGreen
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            if (hb != null) {
                Text(stringResource(R.string.contacts_last_seen, formatTimestamp(hb.timestamp)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (pin.isWatchingMe) {
                Text(stringResource(R.string.map_watching_you), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        IconButton(onClick = onMessage) {
            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = stringResource(R.string.cd_message), tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        }
        if (pin.heartbeat != null) {
            IconButton(onClick = onLocate) {
                Icon(Icons.Default.PinDrop, contentDescription = stringResource(R.string.map_cd_go_location), tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun SosButton(isActive: Boolean, isStarting: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val containerColor = if (isActive) SosRed else SosRedContainer
    val contentColor = if (isActive) Color.White else SosRed
    ExtendedFloatingActionButton(
        onClick = { if (!isStarting) onClick() },
        containerColor = containerColor,
        contentColor = contentColor,
        modifier = modifier.shadow(if (isActive) 12.dp else 4.dp, RoundedCornerShape(16.dp)),
        icon = {
            if (isStarting) {
                CircularProgressIndicator(Modifier.size(18.dp), color = contentColor, strokeWidth = 2.dp)
            } else {
                Icon(Icons.Default.Warning, contentDescription = stringResource(R.string.map_sos))
            }
        },
        text = { Text(if (isActive) stringResource(R.string.map_sos_on) else stringResource(R.string.map_sos), fontWeight = FontWeight.ExtraBold) }
    )
}

private val GeofenceEntity.fillArgb: Int get() = GeofenceColor.fromId(color).argb(30)
private val GeofenceEntity.strokeArgb: Int get() = GeofenceColor.fromId(color).argb(200)

@Composable
private fun MainMapView(
    pins: List<PinData>,
    geofences: List<GeofenceOnMap>,
    userLocation: LatLng?,
    lastMapCenter: Triple<Double, Double, Double>?,
    centerOnUser: Boolean,
    centerOnPin: LatLng?,
    followPin: LatLng?,
    isDark: Boolean,
    onCenteredOnPin: () -> Unit,
    onPinTapped: (PinData) -> Unit,
    modifier: Modifier = Modifier,
    onFenceTapped: ((String) -> Unit)? = null,
    onUserCameraMove: () -> Unit,
    isWatched: Boolean,
    onMyLocationTapped: () -> Unit,
    onSaveMapPosition: (Double, Double, Double) -> Unit,
    context: android.content.Context,
    myPinColor: String = "",
    isSosActive: Boolean = false,
    canRotate: Boolean = true,
    tilted: Boolean = false,
    onTiltedChange: (Boolean) -> Unit = {},
    controlsBelow: Dp = 0.dp,
    mapStartZoom: Double = 16.0,
    mapStartingPoint: String = "OWN_PIN",
    mapFixedLat: Double = 0.0,
    mapFixedLng: Double = 0.0,
    /** The screen was opened with a specific target (contact pin / shared location), which owns
     *  the camera; the Starting Point setting must not position the map in that case. */
    hasExplicitTarget: Boolean = false
) {
    // Zoom values from settings and the saved position are in the legacy (osmdroid) scale;
    // MapGeometry converts them at this boundary.
    val lifecycleOwner = LocalLifecycleOwner.current
    var map by remember { mutableStateOf<LocaMapController?>(null) }
    // Whether the starting-point setting already places the camera, so the own pin must not.
    // The saved-position read lands asynchronously after the first composition, so this is
    // derived on each composition rather than baked into remembered state: re-creating the
    // state when it arrived used to reset a flag that was already consumed, and the next own
    // heartbeat then pulled an already-panned map back onto the user's pin.
    val startingPointPlacesCamera =
        (mapStartingPoint == "FIXED_LOCATION" && mapFixedLat != 0.0 && mapFixedLng != 0.0) ||
            (mapStartingPoint != "OWN_PIN" && mapStartingPoint != "FIT_ALL" && lastMapCenter != null)
    // Set once the camera has been placed (or moved by an explicit target); never reset by the
    // saved position arriving.
    var initialCenterConsumed by remember(mapStartingPoint, mapFixedLat, mapFixedLng) { mutableStateOf(false) }
    // Read through updated state so the effects below see the current value, not the one
    // captured when they were launched.
    val placesCamera by rememberUpdatedState(startingPointPlacesCamera)
    var fitAllDone by remember { mutableStateOf(false) }
    var explicitCenterDone by remember { mutableStateOf(false) }
    val isFitAll = mapStartingPoint == "FIT_ALL"
    // Latest settled camera, saved when the screen pauses or leaves (the MapView itself may
    // already be torn down by then, so it is not queried at that point).
    val lastCamera = remember { arrayOfNulls<Triple<Double, Double, Double>>(1) }
    val saveMapPosition by rememberUpdatedState(onSaveMapPosition)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) lastCamera[0]?.let { (lat, lng, zoom) -> saveMapPosition(lat, lng, zoom) }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            lastCamera[0]?.let { (lat, lng, zoom) -> saveMapPosition(lat, lng, zoom) }
        }
    }

    LaunchedEffect(userLocation, centerOnUser, map) {
        val mv = map ?: return@LaunchedEffect
        if (centerOnUser && userLocation != null) {
            mv.animateTo(userLocation.latitude, userLocation.longitude)
        }
    }

    LaunchedEffect(userLocation, map) {
        val mv = map ?: return@LaunchedEffect
        if (!hasExplicitTarget && userLocation != null && !initialCenterConsumed && !placesCamera && !explicitCenterDone && centerOnPin == null) {
            mv.moveTo(userLocation.latitude, userLocation.longitude)
            initialCenterConsumed = true
        }
    }

    LaunchedEffect(centerOnPin, map) {
        val mv = map ?: return@LaunchedEffect
        if (centerOnPin != null) {
            explicitCenterDone = true
            initialCenterConsumed = true
            fitAllDone = true
            mv.animateTo(centerOnPin.latitude, centerOnPin.longitude)
            onCenteredOnPin()
        }
    }

    // Follow the selected contact: re-centre (keeping the user's zoom) whenever their
    // position changes. Skipped while an explicit centre is pending so the two don't race.
    LaunchedEffect(followPin, map) {
        val mv = map ?: return@LaunchedEffect
        if (followPin == null || centerOnPin != null) return@LaunchedEffect
        explicitCenterDone = true
        initialCenterConsumed = true
        fitAllDone = true
        mv.animateTo(followPin.latitude, followPin.longitude)
    }

    LaunchedEffect(pins, isFitAll, map) {
        val mv = map ?: return@LaunchedEffect
        if (hasExplicitTarget || !isFitAll || fitAllDone || explicitCenterDone || centerOnPin != null) return@LaunchedEffect
        val points = pins.mapNotNull { it.heartbeat?.let { hb -> LatLng(hb.lat, hb.lng) } }
        if (points.isEmpty()) return@LaunchedEffect
        fitAllDone = true
        initialCenterConsumed = true
        mv.fit(points, paddingPx = 150, animate = true, singlePointZoom = mv.zoom)
    }

    // Decode each stored ring once per geofence emission, not again for every layer.
    val decodedFences = remember(geofences) {
        geofences.map { it to GeofencePolygon.decode(it.fence.polygon) }
    }
    val circles = remember(decodedFences) {
        decodedFences.filter { it.second == null }.map { (onMap, _) ->
            MapCircle(onMap.fence.lat, onMap.fence.lng, onMap.fence.radiusMetres.toDouble(), onMap.fence.fillArgb, onMap.fence.strokeArgb, strokeWidthDp = 1.5f)
        }
    }
    val polygons = remember(decodedFences) {
        decodedFences.mapNotNull { (onMap, ring) ->
            ring?.let { MapPolygon(it, onMap.fence.fillArgb, onMap.fence.strokeArgb, strokeWidthDp = 1.5f) }
        }
    }
    val pinMarkers = remember(pins, decodedFences) {
        val labels = decodedFences.mapIndexed { index, (geofenceOnMap, ring) ->
            val fence = geofenceOnMap.fence
            // Circles label above their top edge; a polygon labels at a point that is
            // actually inside it (the vertex-mean centroid can fall outside a concave ring).
            val label = ring?.let { GeoMath.ringLabelPoint(it) }
            MapMarker(
                id = "fence-$index",
                lat = label?.first ?: GeoMath.offsetLatitude(fence.lat, fence.radiusMetres.toDouble()),
                lng = label?.second ?: fence.lng,
                icon = MarkerIconFactory.createGeofenceLabel(context, fence.name, geofenceOnMap.assignedLabel, fence.strokeArgb).bitmap,
                clickable = onFenceTapped != null
            )
        }
        val contacts = pins.mapNotNull { pinData ->
            pinData.heartbeat?.let { hb ->
                MapMarker(
                    id = "pin-${pinData.peer.deviceId}",
                    lat = hb.lat,
                    lng = hb.lng,
                    icon = MarkerIconFactory.create(
                        context, pinData.peer.displayName, pinData.isOverdue, hb.isSos, hb.pinStyle,
                        isLive = pinData.isLive,
                        isWatchingMe = pinData.isWatchingMe
                    ).bitmap,
                    zIndex = 1f
                )
            }
        }
        labels + contacts
    }
    // My own position updates often (GPS jitter), so it is kept apart from the contact pins.
    val myMarker = userLocation?.let { loc ->
        MapMarker(
            id = "me",
            lat = loc.latitude,
            lng = loc.longitude,
            icon = MarkerIconFactory.createMyLocationIcon(context, myPinColor, isSosActive, isWatched).bitmap,
            anchor = MarkerAnchor.CENTER,
            // Tappable only while watched, to show who; otherwise taps fall through as before.
            clickable = isWatched,
            zIndex = 2f
        )
    }
    // A moving contact's heading is its own rotated symbol, so the pin bitmap and its texture
    // stay the same as the contact turns. Only a contact that is genuinely moving (the same
    // gate as the speed chip) and whose fix is current gets one: a stale/overdue pin must not
    // imply a live direction.
    val directionArrows = remember(pins) {
        pins.mapNotNull { pinData ->
            val hb = pinData.heartbeat ?: return@mapNotNull null
            val moving = !pinData.isOverdue && hb.speed > 0f &&
                !hb.motionState.equals("STATIONARY", ignoreCase = true)
            if (!moving) return@mapNotNull null
            val arrow = MarkerIconFactory.directionArrow(
                context, pinData.peer.displayName, hb.pinColor, hb.isSos, pinData.isOverdue
            )
            MapArrow(
                id = "arrow-${pinData.peer.deviceId}",
                lat = hb.lat,
                lng = hb.lng,
                icon = arrow,
                rotationDegrees = hb.bearing,
                zIndex = 1f
            )
        }
    }
    val arrowOffsetY = remember(context) {
        MarkerIconFactory.arrowGeometry(context.resources.displayMetrics.density).offsetY
    }
    val currentPins by rememberUpdatedState(pins)

    LocaMap(
        modifier = modifier,
        isDark = isDark,
        markers = if (myMarker != null) pinMarkers + myMarker else pinMarkers,
        arrows = directionArrows,
        arrowOffsetY = arrowOffsetY,
        circles = circles,
        polygons = polygons,
        showScaleBar = true,
        canRotate = canRotate,
        tilted = tilted,
        onTiltedChange = onTiltedChange,
        controlsBelow = controlsBelow,
        onMarkerClick = { id ->
            when {
                id == "me" -> onMyLocationTapped()
                id.startsWith("fence-") -> {
                    val index = id.removePrefix("fence-").toIntOrNull()
                    geofences.getOrNull(index ?: -1)?.let { onFenceTapped?.invoke(it.fence.id) }
                }
                else -> currentPins.firstOrNull { "pin-${it.peer.deviceId}" == id }?.let(onPinTapped)
            }
        },
        onCameraIdle = { target, zoom ->
            lastCamera[0] = Triple(target.latitude, target.longitude, MapGeometry.toLegacyZoom(zoom))
        },
        onUserCameraMove = onUserCameraMove,
        onReady = { controller ->
            val startZoom = MapGeometry.fromLegacyZoom(mapStartZoom)
            // A requested target owns the camera: aim at it now if it is already resolved, else
            // keep the previous camera (never the Starting Point setting) until the focus effect
            // moves us - otherwise a fixed starting point parks the map where the user did not
            // ask to be, and a slow target lookup looks like the jump silently failed.
            val focus = if (hasExplicitTarget) followPin ?: centerOnPin else null
            when {
                focus != null -> controller.moveTo(focus.latitude, focus.longitude, startZoom)
                hasExplicitTarget && lastMapCenter != null -> {
                    val (lat, lng, zoom) = lastMapCenter
                    controller.moveTo(lat, lng, MapGeometry.fromLegacyZoom(zoom))
                }
                hasExplicitTarget -> controller.map.moveCamera(CameraUpdateFactory.zoomTo(startZoom))
                isFitAll -> controller.map.moveCamera(CameraUpdateFactory.zoomTo(startZoom))
                mapStartingPoint == "FIXED_LOCATION" && mapFixedLat != 0.0 && mapFixedLng != 0.0 ->
                    controller.moveTo(mapFixedLat, mapFixedLng, startZoom)
                lastMapCenter != null -> {
                    val (lat, lng, zoom) = lastMapCenter
                    controller.moveTo(lat, lng, MapGeometry.fromLegacyZoom(zoom))
                }
                else -> controller.map.moveCamera(CameraUpdateFactory.zoomTo(startZoom))
            }
            map = controller
        }
    )
}

@Composable
private fun PinInfoSheet(
    pin: PinData,
    address: String?,
    formatTimestamp: (Long) -> String,
    onDismiss: () -> Unit,
    onMessage: () -> Unit,
    onViewHistory: () -> Unit,
    isFollowing: Boolean = true,
    onFollow: () -> Unit = {},
    liveSessionEnded: Boolean = false,
    onResumeLive: () -> Unit = {}
) {
    val hb = pin.heartbeat
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(12.dp)
            .clip(RoundedCornerShape(20.dp)),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        shadowElevation = 16.dp
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PinAvatar(pin, size = 44.dp, style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(pin.peer.displayName.ifBlank { stringResource(R.string.fallback_unknown) }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (hb?.isSos == true) Text(stringResource(R.string.map_sos_active), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = SosRed)
                        else if (pin.isOverdue) Text(stringResource(R.string.map_overdue), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        else if (pin.isLive) Text(stringResource(R.string.map_live), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = LiveGreen)
                        if (pin.isWatchingMe) Text(stringResource(R.string.map_watching_you), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_close)) }
            }
            if (hb != null) {
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(12.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatChip(stringResource(R.string.map_stat_last_seen), formatTimestamp(hb.timestamp))
                    StatChip(stringResource(R.string.map_stat_battery), "${hb.battery}%")
                    StatChip(stringResource(R.string.map_stat_accuracy), "±${DisplayFormat.distanceValue(hb.accuracy.toDouble())}")
                    StatChip(stringResource(R.string.map_stat_motion), motionLabel(hb.motionState))
                    if (!hb.motionState.equals("STATIONARY", ignoreCase = true) && hb.speed > 0f) StatChip(stringResource(R.string.map_stat_speed), "${DisplayFormat.speedValue(hb.speed)} ${DisplayFormat.bearingToCardinal(hb.bearing)}")
                    if (hb.altitude != 0.0) StatChip(stringResource(R.string.map_stat_elevation), DisplayFormat.elevationValue(hb.altitude))
                }
                address?.let {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.LocationOn, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    }
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.contacts_no_location_yet), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // The live session for this contact reached its time limit (LIVE_VIEW_MAX_SESSION_MS):
            // say why the pin stopped updating live, and let the user start a new session.
            if (liveSessionEnded) {
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.map_live_session_ended),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onResumeLive) { Text(stringResource(R.string.map_live_resume)) }
                }
            }
            Spacer(Modifier.height(16.dp))
            // Offered once the user has dragged away from the contact (which stops following),
            // so they can snap back and keep tracking them without re-tapping the pin.
            if (!isFollowing && hb != null) {
                FilledTonalButton(onClick = onFollow, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.MyLocation, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.map_follow_contact))
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onViewHistory, modifier = Modifier.weight(1f)) { Icon(Icons.Default.History, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.tab_history)) }
                Button(onClick = onMessage, modifier = Modifier.weight(1f)) { Icon(Icons.AutoMirrored.Filled.Chat, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.cd_message)) }
            }
        }
    }
}

@Composable
private fun motionLabel(motionState: String): String = stringResource(motionLabelResource(motionState))

@Composable
private fun StatChip(label: String, value: String) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

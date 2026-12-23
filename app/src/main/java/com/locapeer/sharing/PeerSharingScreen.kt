package com.locapeer.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import com.locapeer.supervised.supervisionAccessGranted
import com.locapeer.ui.components.CardDivider
import com.locapeer.ui.components.rememberCountdownSeconds
import com.locapeer.ui.components.CategoryRow
import com.locapeer.ui.theme.locaPeerTopAppBarColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeerSharingScreen(
    peerId: String,
    peerName: String,
    onNavigateBack: () -> Unit,
    onNavigateToControls: () -> Unit = {},
    onNavigateToPrivacy: () -> Unit = {},
    onNavigateToAlerts: () -> Unit = {},
    onNavigateToSecurity: () -> Unit = {},
    onNavigateToGeofences: () -> Unit = {},
    onNavigateToLocationHistory: () -> Unit = {},
    onNavigateToMessaging: () -> Unit = {},
    onNavigateToRetention: () -> Unit = {},
    vm: PeerSharingViewModel = hiltViewModel(),
) {
    if (!supervisionAccessGranted(onNavigateBack)) return

    LaunchedEffect(peerId) { vm.init(peerId) }

    val state by vm.uiState.collectAsStateWithLifecycle()
    val cfg = state.config
    val tempShareEndsAt = cfg?.temporaryShareEndsAtEpochSeconds
    val nowSec = rememberCountdownSeconds(tempShareEndsAt)
    val tempShareActive = tempShareEndsAt?.takeIf { it > nowSec }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(stringResource(R.string.peer_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ── Peer Header ──────────────────────────────────────────────────
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            peerName.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Text(
                        peerName,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // ── Active Temporary Share (Keep prominent on landing) ───────────
            if (tempShareActive != null) {
                item {
                    ActiveTempShareCard(
                        peerName = peerName,
                        endsAtEpochSeconds = tempShareActive,
                        nowEpochSeconds = nowSec,
                        onStop = { vm.clearTemporaryShare() },
                    )
                }
            }

            // ── Category List ────────────────────────────────────────────────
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
                            title = stringResource(R.string.peer_category_sharing_title),
                            subtitle = stringResource(R.string.peer_category_sharing_subtitle),
                            onClick = onNavigateToControls
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.History,
                            title = stringResource(R.string.peer_location_history),
                            subtitle = stringResource(R.string.peer_location_history_sub, peerName),
                            onClick = onNavigateToLocationHistory
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Shield,
                            title = stringResource(R.string.peer_category_safety_title),
                            subtitle = stringResource(R.string.peer_category_safety_subtitle),
                            onClick = onNavigateToAlerts
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Fence,
                            title = stringResource(R.string.settings_geofences),
                            subtitle = stringResource(R.string.peer_geofences_sub, peerName),
                            onClick = onNavigateToGeofences
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.PrivacyTip,
                            title = stringResource(R.string.peer_category_privacy_title),
                            subtitle = stringResource(R.string.peer_category_privacy_subtitle),
                            onClick = onNavigateToPrivacy
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.AutoMirrored.Filled.Chat,
                            title = stringResource(R.string.peer_category_messaging_title),
                            subtitle = stringResource(R.string.peer_category_messaging_subtitle),
                            onClick = onNavigateToMessaging
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.DeleteSweep,
                            title = stringResource(R.string.peer_category_retention_title),
                            subtitle = stringResource(R.string.peer_category_retention_subtitle),
                            onClick = onNavigateToRetention
                        )
                        CardDivider()
                        CategoryRow(
                            icon = Icons.Default.Security,
                            title = stringResource(R.string.peer_category_security_title),
                            subtitle = stringResource(R.string.peer_category_security_subtitle),
                            onClick = onNavigateToSecurity
                        )
                    }
                }
            }
        }
    }
}

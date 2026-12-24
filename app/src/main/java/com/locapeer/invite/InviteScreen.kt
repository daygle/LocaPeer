package com.locapeer.invite

import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.app.ActivityCompat
import com.google.accompanist.permissions.shouldShowRationale
import com.locapeer.onboarding.PermissionManager
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import com.locapeer.R

private enum class InviteTab { MY_INVITE, ADD_CONTACT }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun InviteScreen(
    onNavigateBack: () -> Unit,
    inviteData: String? = null,
    inviteVm: InviteViewModel = hiltViewModel(),
    scanVm: ScanViewModel = hiltViewModel(),
) {
    var selectedTab by rememberSaveable { mutableStateOf(if (inviteData != null) InviteTab.ADD_CONTACT else InviteTab.MY_INVITE) }
    val context = LocalContext.current

    LaunchedEffect(inviteData) {
        inviteData?.let { scanVm.processOpenedLink(it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(stringResource(R.string.contacts_cd_qr_invite), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            PrimaryTabRow(selectedTabIndex = if (selectedTab == InviteTab.MY_INVITE) 0 else 1) {
                Tab(
                    selected = selectedTab == InviteTab.MY_INVITE,
                    onClick = { selectedTab = InviteTab.MY_INVITE },
                    text = { Text(stringResource(R.string.invite_tab_my_invite)) },
                    icon = { Icon(Icons.Default.QrCode2, null) }
                )
                Tab(
                    selected = selectedTab == InviteTab.ADD_CONTACT,
                    onClick = { selectedTab = InviteTab.ADD_CONTACT },
                    text = { Text(stringResource(R.string.invite_tab_add_contact)) },
                    icon = { Icon(Icons.Default.PersonAdd, null) }
                )
            }

            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                modifier = Modifier.fillMaxSize()
            ) { tab ->
                when (tab) {
                    InviteTab.MY_INVITE -> MyInviteTab(inviteVm, context)
                    InviteTab.ADD_CONTACT -> AddContactTab(scanVm, onNavigateBack)
                }
            }
        }
    }
}

@Composable
private fun MyInviteTab(vm: InviteViewModel, context: android.content.Context) {
    val state by vm.state.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                stringResource(R.string.invite_your_qr_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                stringResource(R.string.invite_your_qr_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }

        Card(
            modifier = Modifier.size(280.dp),
            shape = RoundedCornerShape(24.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Box(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                // Local val instead of a null-check + "!!": the delegated StateFlow read can
                // re-evaluate between the check and the !!, so capture once and smart-cast.
                val qrBitmap = state.qrBitmap
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.invite_qr_cd),
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (state.error) {
                    Text(stringResource(R.string.invite_qr_error), color = MaterialTheme.colorScheme.error)
                } else {
                    CircularProgressIndicator()
                }
            }
        }

        Button(
            onClick = {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, state.inviteLink)
                }
                context.startActivity(Intent.createChooser(intent, context.getString(R.string.invite_share_link)))
            },
            enabled = state.inviteLink.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Default.Share, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.invite_share_link))
        }

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(Icons.Default.Lock, null, modifier = Modifier.size(20.dp).padding(top = 2.dp))
                Text(
                    stringResource(R.string.invite_encryption_note),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun AddContactTab(vm: ScanViewModel, onDone: () -> Unit) {
    val context = LocalContext.current
    var askedForCamera by rememberSaveable { mutableStateOf(false) }
    var rationaleBefore by rememberSaveable { mutableStateOf(false) }
    val activity = LocalActivity.current
    fun cameraRationale() = activity != null &&
        ActivityCompat.shouldShowRequestPermissionRationale(activity, android.Manifest.permission.CAMERA)
    val cameraPermission = rememberPermissionState(android.Manifest.permission.CAMERA) { granted ->
        askedForCamera = true
        if (!granted && PermissionManager.refusedWithoutAsking(rationaleBefore, cameraRationale())) {
            PermissionManager.openAppDetailsSettings(context)
        }
    }
    val scanState by vm.scanState.collectAsStateWithLifecycle()
    var pasteText by remember { mutableStateOf("") }
    var cameraUnavailable by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (scanState.success) {
            SuccessView(scanState.addedName, onDone, vm)
        } else if (scanState.pendingName != null) {
            ConfirmView(scanState.pendingName.orEmpty(), vm)
        } else if (scanState.awaitingSupervisor) {
            // Supervised devices: the add is a per-action decision. The supervisor sees
            // THIS contact's name and approves or denies it before anything is stored.
            Column(
                modifier = Modifier.padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                CircularProgressIndicator()
                Text(
                    stringResource(R.string.scan_add_waiting),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center
                )
                Text(
                    stringResource(R.string.scan_add_waiting_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                TextButton(onClick = { vm.cancelSupervisorRequest() }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        } else {
            if (cameraPermission.status.isGranted) {
                Box(modifier = Modifier.height(300.dp).fillMaxWidth()) {
                    // The scanner stays mounted while the message is up, so it keeps retrying in
                    // the background and reports as soon as the camera comes back.
                    QrScannerView(
                        onQrCode = vm::processQrCode,
                        onCameraUnavailable = { cameraUnavailable = true },
                        onCameraAvailable = { cameraUnavailable = false },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (cameraUnavailable) {
                        // Without this the failure is an empty black rectangle: another app
                        // holding the camera is the common cause, so name it.
                        CameraUnavailableView()
                    } else {
                        Surface(
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                        ) {
                            Text(stringResource(R.string.invite_point_camera), modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.CameraAlt, null, modifier = Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    Text(stringResource(R.string.invite_camera_required_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.invite_camera_required_message), textAlign = TextAlign.Center)
                    // Refused for good: Android no longer asks, so only its settings can allow it.
                    if (askedForCamera && !cameraPermission.status.shouldShowRationale) {
                        Button(onClick = { PermissionManager.openAppDetailsSettings(context) }) {
                            Text(stringResource(R.string.onboarding_bg_open_settings))
                        }
                    } else {
                        Button(onClick = {
                            rationaleBefore = cameraRationale()
                            cameraPermission.launchPermissionRequest()
                        }) {
                            Text(stringResource(R.string.scan_grant_permission))
                        }
                    }
                }
            }

            // Paste Section
            Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.invite_paste_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = pasteText,
                    onValueChange = { pasteText = it },
                    placeholder = { Text("locapeer://invite?data=...") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 3,
                    shape = RoundedCornerShape(16.dp)
                )
                Button(
                    onClick = { vm.processInviteLink(pasteText.trim()) },
                    enabled = pasteText.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(Icons.Default.ContentPaste, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.invite_process_link))
                }
                scanState.error?.let { error ->
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun CameraUnavailableView() {
    Column(
        // Opaque: the scanner underneath is still retrying, and a half-black preview behind
        // this text would be unreadable.
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Default.CameraAlt,
            null,
            modifier = Modifier.size(36.dp),
            tint = MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.invite_camera_unavailable_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.invite_camera_unavailable_message),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun SuccessView(name: String, onDone: () -> Unit, vm: ScanViewModel) {
    Column(
        modifier = Modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(Icons.Default.CheckCircle, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.scan_request_sent_title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.invite_success_message, name), textAlign = TextAlign.Center)
        Button(onClick = { vm.reset(); onDone() }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.common_done))
        }
    }
}

@Composable
private fun ConfirmView(name: String, vm: ScanViewModel) {
    Column(
        modifier = Modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(Icons.Default.PersonAdd, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.invite_confirm_add_title, name), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.invite_confirm_add_message), textAlign = TextAlign.Center)
        Button(onClick = { vm.confirmAdd() }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.scan_add_share))
        }
        TextButton(onClick = { vm.reset() }) {
            Text(stringResource(R.string.common_cancel))
        }
    }
}

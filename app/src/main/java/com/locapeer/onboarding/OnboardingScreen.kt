package com.locapeer.onboarding

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.shouldShowRationale
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import com.locapeer.R

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun OnboardingScreen(
    vm: OnboardingViewModel,
    onComplete: () -> Unit
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val basicPermissionsState = rememberMultiplePermissionsState(
        permissions = PermissionManager.LOCATION_PERMISSIONS + PermissionManager.OPTIONAL_PERMISSIONS
    )

    val backgroundLocationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            vm.nextStep()
        } else {
            vm.setPermissionDenied(true)
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(top = 32.dp, bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (state.isLoading && state.step != OnboardingStep.IDENTITY) {
                androidx.compose.material3.CircularProgressIndicator()
                return@Column
            }
            when (state.step) {
                OnboardingStep.IDENTITY -> IdentityStep(state, vm)
                OnboardingStep.BACKUP -> BackupStep(state, vm)
                OnboardingStep.PERMISSIONS -> PermissionsStep(basicPermissionsState) { vm.nextStep() }
                OnboardingStep.BACKGROUND_LOCATION -> BackgroundLocationStep(
                    showError = state.showPermissionDeniedError,
                    onOpenSettings = {
                        vm.setPermissionDenied(false)
                        when {
                            // Android 11+ silently denies a runtime background-location
                            // request; "Allow all the time" only exists in system settings.
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                                PermissionManager.openAppDetailsSettings(context)
                            // ACCESS_BACKGROUND_LOCATION first exists in Android 10 (29);
                            // below that fine location already covers background access.
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                            else -> vm.nextStep()
                        }
                    },
                    onNext = {
                        vm.setPermissionDenied(false)
                        vm.nextStep()
                    }
                )
                OnboardingStep.BATTERY -> BatteryStep {
                    PermissionManager.requestBatteryOptimizationExemption(context)
                    vm.nextStep()
                }
                OnboardingStep.ALARMS -> AlarmsStep {
                    if (vm.state.value.step == OnboardingStep.ALARMS) vm.nextStep()
                }
                OnboardingStep.DONE -> DoneStep { vm.complete(onComplete) }
            }
        }
    }
}

@Composable
private fun IdentityStep(state: OnboardingState, vm: OnboardingViewModel) {
    var showImportDialog by remember { mutableStateOf(false) }
    var importInput by remember { mutableStateOf("") }

    // Close the dialog after each successful import, keyed on the import count. Testing "a public
    // key exists" closed it when the start-up key generation merely finished: the restore button
    // stays enabled while that runs, so a tap in that window was swept away. The count, unlike
    // the restored flag, changes on a second import too, so re-running a restore still closes.
    LaunchedEffect(state.completedImports) {
        if (state.completedImports > 0) {
            importInput = ""
            showImportDialog = false
        }
    }

    if (showImportDialog) {
        AlertDialog(
            properties = androidx.compose.ui.window.DialogProperties(
                securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn
            ),
            onDismissRequest = { importInput = ""; showImportDialog = false; vm.clearImportError() },
            icon = { Icon(Icons.Default.VpnKey, contentDescription = null) },
            title = { Text(stringResource(R.string.onboarding_restore_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(R.string.onboarding_restore_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = importInput,
                        onValueChange = { importInput = it; vm.clearImportError() },
                        label = { Text(stringResource(R.string.onboarding_private_key_hex)) },
                        singleLine = true,
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                        isError = state.importError != null,
                        supportingText = state.importError?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
                        // Password type, so the keyboard neither learns nor suggests the key.
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            keyboardType = KeyboardType.Password
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { vm.importPrivateKey(importInput) },
                    enabled = importInput.isNotBlank() && !state.isLoading
                ) { Text(stringResource(R.string.common_restore)) }
            },
            dismissButton = {
                TextButton(onClick = { importInput = ""; showImportDialog = false; vm.clearImportError() }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    Box(
        modifier = Modifier
            .size(100.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = Color.Unspecified
        )
    }

    Spacer(Modifier.height(32.dp))

    Text(
        stringResource(R.string.app_name),
        style = MaterialTheme.typography.displayMedium,
        color = MaterialTheme.colorScheme.primary
    )

    Spacer(Modifier.height(12.dp))

    Text(
        stringResource(R.string.onboarding_tagline),
        style = MaterialTheme.typography.bodyLarge,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Spacer(Modifier.height(48.dp))

    FeatureRow(
        icon = Icons.Default.Lock,
        title = stringResource(R.string.onboarding_feature_e2e_title),
        subtitle = stringResource(R.string.onboarding_feature_e2e_subtitle)
    )
    Spacer(Modifier.height(20.dp))
    FeatureRow(
        icon = Icons.Default.CloudOff,
        title = stringResource(R.string.onboarding_feature_servers_title),
        subtitle = stringResource(R.string.onboarding_feature_servers_subtitle)
    )
    Spacer(Modifier.height(20.dp))
    FeatureRow(
        icon = Icons.Default.PhoneAndroid,
        title = stringResource(R.string.onboarding_feature_phone_title),
        subtitle = stringResource(R.string.onboarding_feature_phone_subtitle)
    )

    Spacer(Modifier.height(48.dp))

    Text(
        stringResource(R.string.onboarding_name_prompt),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(Modifier.height(16.dp))

    OutlinedTextField(
        value = state.displayName,
        onValueChange = vm::setDisplayName,
        label = { Text(stringResource(R.string.settings_display_name_label)) },
        placeholder = { Text(stringResource(R.string.onboarding_name_placeholder)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(
            onDone = {
                if (state.displayName.isNotBlank() && !state.isLoading) vm.nextStep()
            }
        )
    )

    Spacer(Modifier.height(32.dp))

    val identityFailed = !state.isLoading && state.publicKeyHex.isBlank()
    if (identityFailed) {
        Text(stringResource(R.string.app_lock_crypto_failed), color = MaterialTheme.colorScheme.error)
    }
    Button(
        onClick = { if (identityFailed) vm.retryIdentity() else vm.nextStep() },
        enabled = !state.isLoading && (identityFailed || state.displayName.isNotBlank()),
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(stringResource(if (identityFailed) R.string.common_try_again else R.string.onboarding_get_started), style = MaterialTheme.typography.titleMedium)
    }

    Spacer(Modifier.height(12.dp))

    TextButton(
        onClick = { showImportDialog = true },
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.onboarding_restore_from_backup))
    }

    Spacer(Modifier.height(16.dp))

    Text(
        stringResource(R.string.onboarding_key_note),
        style = MaterialTheme.typography.labelSmall,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.outline
    )
}

/**
 * Proactive "back up your identity" step for a freshly generated key (skipped for users who
 * restored an existing key). Reveals the private key on demand - the same value Settings -> View
 * Private Key shows, under the app-wide FLAG_SECURE - so the user can copy and store it before
 * they have anything to lose. Non-blocking: "back up later" always proceeds.
 */
@Composable
private fun BackupStep(state: OnboardingState, vm: OnboardingViewModel) {
    val context = LocalContext.current
    // Resolve at composition time: lint forbids Context.getString() from inside a click lambda
    // because a config change wouldn't invalidate it.
    val copiedMessage = stringResource(R.string.onboarding_backup_copied)
    var confirmed by remember { mutableStateOf(false) }
    val key = state.privateKeyHex

    StepHeader(
        icon = Icons.Default.VpnKey,
        title = stringResource(R.string.onboarding_backup_title),
        description = stringResource(R.string.onboarding_backup_desc)
    )

    Spacer(Modifier.height(24.dp))

    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Text(
                stringResource(R.string.onboarding_backup_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }

    Spacer(Modifier.height(24.dp))

    if (key.isEmpty()) {
        Button(
            onClick = { vm.revealPrivateKey() },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.onboarding_backup_reveal))
        }
    } else {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                key,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.padding(16.dp)
            )
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                // Marked sensitive: a plain clip shows the key in the Android 13+ clipboard preview.
                clipboard.setPrimaryClip(privateKeyClipData(key))
                android.widget.Toast.makeText(
                    context, copiedMessage, android.widget.Toast.LENGTH_SHORT
                ).show()
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.onboarding_backup_copy))
        }
        Spacer(Modifier.height(16.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clickable { confirmed = !confirmed }
        ) {
            Checkbox(checked = confirmed, onCheckedChange = { confirmed = it })
            Text(stringResource(R.string.onboarding_backup_confirm), style = MaterialTheme.typography.bodyMedium)
        }
    }

    Spacer(Modifier.height(24.dp))

    Button(
        onClick = { vm.nextStep() },
        enabled = confirmed,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(stringResource(R.string.onboarding_backup_continue), style = MaterialTheme.typography.titleMedium)
    }

    Spacer(Modifier.height(8.dp))

    TextButton(onClick = { vm.nextStep() }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.onboarding_backup_later))
    }

    Spacer(Modifier.height(12.dp))

    Text(
        stringResource(R.string.onboarding_backup_note),
        style = MaterialTheme.typography.labelSmall,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.outline
    )
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun PermissionsStep(
    permissionsState: com.google.accompanist.permissions.MultiplePermissionsState,
    onNext: () -> Unit
) {
    StepHeader(
        icon = Icons.AutoMirrored.Filled.FactCheck,
        title = stringResource(R.string.onboarding_permissions_title),
        description = stringResource(R.string.onboarding_permissions_desc)
    )

    Spacer(Modifier.height(48.dp))

    // Advance once location is granted at either precision: "Approximate" (coarse only) is a
    // valid choice the app works with, and requiring both left anyone who picked it stuck here.
    // The optional ones (notifications, camera, activity recognition) are requested in the same
    // prompt but their denial must not block onboarding - tracking still works without them.
    val locationStates = permissionsState.permissions.filter { it.permission in PermissionManager.LOCATION_PERMISSIONS }
    val requiredGranted = locationStates.any { it.status.isGranted }
    // After a refusal or two Android stops showing the location prompt, and the button would
    // then silently do nothing. Once asked and no longer promptable, send the user to the app's
    // system settings instead, where location can still be allowed.
    val context = LocalContext.current
    var asked by remember { mutableStateOf(false) }
    val canStillPrompt = locationStates.any { it.status.shouldShowRationale }

    // Explain what's about to be asked - especially the optional physical-activity
    // access - before the system dialogs appear, so the prompts have context.
    var showRationale by remember { mutableStateOf(false) }
    if (showRationale) {
        AlertDialog(
            onDismissRequest = { showRationale = false },
            icon = { Icon(Icons.AutoMirrored.Filled.FactCheck, contentDescription = null) },
            title = { Text(stringResource(R.string.onboarding_before_ask_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.onboarding_before_ask_intro))
                    Text(stringResource(R.string.onboarding_before_ask_location))
                    Text(stringResource(R.string.onboarding_before_ask_camera))
                    Text(stringResource(R.string.onboarding_before_ask_notifications))
                    Text(stringResource(R.string.onboarding_before_ask_activity))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showRationale = false
                    asked = true
                    permissionsState.launchMultiplePermissionRequest()
                }) { Text(stringResource(R.string.common_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { showRationale = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (requiredGranted) {
        LaunchedEffect(Unit) { onNext() }
    } else {
        Button(
            onClick = {
                if (asked && !canStillPrompt) PermissionManager.openAppDetailsSettings(context)
                else showRationale = true
            },
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(stringResource(R.string.onboarding_grant_permissions), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun BackgroundLocationStep(
    showError: Boolean,
    onOpenSettings: () -> Unit,
    onNext: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // Background location is a settings-only grant on Android 11+ ("Allow all the time"
    // lives in the system settings page, not in a runtime dialog), so re-read the grant
    // each time we return to the foreground. Without a skip button the old loop (request
    // -> silently denied -> error) stranded onboarding there.
    var bgGranted by remember { mutableStateOf(PermissionManager.hasBackgroundLocation(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                bgGranted = PermissionManager.hasBackgroundLocation(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    StepHeader(
        icon = Icons.Default.LocationOn,
        title = stringResource(R.string.onboarding_bg_location_title),
        description = stringResource(R.string.onboarding_bg_location_desc)
    )

    if (showError) {
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.onboarding_bg_location_error),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.onboarding_bg_location_hint),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }

    Spacer(Modifier.height(48.dp))

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = if (bgGranted) onNext else onOpenSettings,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                if (bgGranted) stringResource(R.string.common_continue)
                else stringResource(R.string.onboarding_bg_open_settings),
                style = MaterialTheme.typography.titleMedium
            )
        }
        // Background sharing is optional - "while using the app" keeps tracking working
        // whenever the app is open, and the service degrades gracefully without it.
        // Never trap onboarding on this grant.
        if (!bgGranted) {
            TextButton(
                onClick = onNext,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.onboarding_bg_skip))
            }
        }
    }
}

@Composable
private fun BatteryStep(onNext: () -> Unit) {
    StepHeader(
        icon = Icons.Default.BatteryChargingFull,
        title = stringResource(R.string.onboarding_battery_title),
        description = stringResource(R.string.onboarding_battery_desc)
    )

    Spacer(Modifier.height(48.dp))

    Button(
        onClick = onNext,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(stringResource(R.string.onboarding_disable_optimizations), style = MaterialTheme.typography.titleMedium)
    }
}

/** From Android 14 exact alarms are off until allowed, unless the battery step was accepted. */
@Composable
private fun AlarmsStep(onNext: () -> Unit) {
    val context = LocalContext.current
    // Back from the battery dialog or the system screen: go on once they are allowed.
    LifecycleResumeEffect(Unit) {
        if (PermissionManager.canScheduleExactAlarms(context)) onNext()
        onPauseOrDispose { }
    }

    StepHeader(
        icon = Icons.Default.Alarm,
        title = stringResource(R.string.perm_exact_alarm_title),
        description = stringResource(R.string.perm_exact_alarm_denied)
    )

    Spacer(Modifier.height(48.dp))

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PermissionManager.openExactAlarmSettings(context)
            },
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(stringResource(R.string.onboarding_bg_open_settings), style = MaterialTheme.typography.titleMedium)
        }
        TextButton(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.onboarding_bg_skip))
        }
    }
}

@Composable
private fun DoneStep(onComplete: () -> Unit) {
    StepHeader(
        icon = Icons.Default.CheckCircle,
        title = stringResource(R.string.onboarding_done_title),
        description = stringResource(R.string.onboarding_done_desc)
    )

    Spacer(Modifier.height(48.dp))

    Button(
        onClick = onComplete,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(stringResource(R.string.onboarding_start_using), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun StepHeader(icon: ImageVector, title: String, description: String) {
    Box(
        modifier = Modifier
            .size(80.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, null, Modifier.size(40.dp), MaterialTheme.colorScheme.onSecondaryContainer)
    }
    Spacer(Modifier.height(24.dp))
    Text(title, style = MaterialTheme.typography.headlineMedium)
    Spacer(Modifier.height(16.dp))
    Text(
        description,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun FeatureRow(icon: ImageVector, title: String, subtitle: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
        }
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

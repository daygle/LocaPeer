package com.locapeer.supervised

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SupervisionGate(
    unlockState: SupervisedModeManager.UnlockState,
    onRequestAccess: () -> String,
    onReset: () -> Unit,
    onNavigateBack: (() -> Unit)? = null,
    onUnlocked: () -> Unit
) {
    // The unlock state is shared by every gate, so this gate opens only for the answer to its
    // own request. Without the id check, one approval would open whichever gate is shown next.
    var askedRequestId by remember { mutableStateOf<String?>(null) }
    val state = if (unlockState.belongsTo(askedRequestId)) unlockState else SupervisedModeManager.UnlockState.Idle

    // Reset singleton unlock state when this screen leaves composition so a subsequent
    // supervised screen cannot inherit the Approved state and bypass the gate.
    DisposableEffect(Unit) {
        onDispose { onReset() }
    }

    LaunchedEffect(state) {
        if (state is SupervisedModeManager.UnlockState.Approved) onUnlocked()
    }

    Scaffold(
        topBar = {
            if (onNavigateBack != null) {
                TopAppBar(
                    colors = locaPeerTopAppBarColors(),
                    title = {},
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                        }
                    }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                Icons.Default.Lock,
                contentDescription = null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.gate_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.gate_message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(32.dp))

            when (state) {
                is SupervisedModeManager.UnlockState.Idle -> {
                    Button(
                        onClick = { askedRequestId = onRequestAccess() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.gate_request_access)) }
                }
                is SupervisedModeManager.UnlockState.Requesting -> {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        stringResource(R.string.gate_waiting),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    TextButton(onClick = onReset) { Text(stringResource(R.string.common_cancel)) }
                }
                is SupervisedModeManager.UnlockState.Denied -> {
                    Text(
                        stringResource(R.string.gate_denied),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onReset, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.common_try_again)) }
                }
                is SupervisedModeManager.UnlockState.TimedOut -> {
                    Text(
                        stringResource(R.string.gate_timed_out),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onReset, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.common_try_again)) }
                }
                is SupervisedModeManager.UnlockState.Approved -> CircularProgressIndicator()
            }
        }
    }
}

/**
 * True once a supervised device may show the calling screen: at once when supervision does not
 * apply, else after the supervisor approves. Until then this draws the gate, and the caller must
 * draw nothing: `if (!supervisionAccessGranted(onNavigateBack)) return`.
 */
@Composable
internal fun supervisionAccessGranted(onNavigateBack: () -> Unit): Boolean {
    val vm: SupervisionGateViewModel = hiltViewModel()
    val supervised by vm.supervisedModeEnabled.collectAsStateWithLifecycle()
    val unlockState by vm.unlockState.collectAsStateWithLifecycle()
    // An approval ends with the supervision it was given under.
    var unlocked by remember(supervised) { mutableStateOf(false) }
    if (supervised == null) {
        SupervisionGateLoading()
        return false
    }
    if (supervised == false || unlocked) return true
    SupervisionGate(
        unlockState = unlockState,
        onRequestAccess = vm::requestAccess,
        onReset = vm::reset,
        onNavigateBack = onNavigateBack
    ) { unlocked = true }
    return false
}

/** Shown by a gated screen until it knows whether supervision applies (see SupervisionGateViewModel). */
@Composable
private fun SupervisionGateLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

/** True when [this] state is the answer to the request [requestId] this gate made. */
private fun SupervisedModeManager.UnlockState.belongsTo(requestId: String?): Boolean = when (this) {
    is SupervisedModeManager.UnlockState.Idle -> true
    is SupervisedModeManager.UnlockState.Requesting -> requestId != null && this.requestId == requestId
    is SupervisedModeManager.UnlockState.Approved -> requestId != null && this.requestId == requestId
    is SupervisedModeManager.UnlockState.Denied -> requestId != null && this.requestId == requestId
    is SupervisedModeManager.UnlockState.TimedOut -> requestId != null && this.requestId == requestId
}

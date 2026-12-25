package com.locapeer.support

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import com.locapeer.ui.theme.locaPeerTopAppBarColors

/** Optional tips. Nothing in the app depends on them. */
@Composable
fun SupportScreen(onNavigateBack: () -> Unit, vm: SupportViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    SupportContent(
        state = state,
        onNavigateBack = onNavigateBack,
        onTip = { tip -> activity?.let { vm.give(it, tip) } },
        onRetry = vm::load,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SupportContent(
    state: TipState,
    onNavigateBack: () -> Unit,
    onTip: (Tip) -> Unit,
    onRetry: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(stringResource(R.string.support_title)) },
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                stringResource(R.string.support_body),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                stringResource(R.string.support_details),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )

            state.notice?.let { NoticeCard(it) }

            when {
                state.loading -> CircularProgressIndicator()
                state.tips.isEmpty() -> {
                    Text(
                        stringResource(R.string.support_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(onClick = onRetry) {
                        Text(stringResource(R.string.common_try_again))
                    }
                }
                else -> state.tips.forEach { tip ->
                    Button(onClick = { onTip(tip) }, modifier = Modifier.fillMaxWidth()) {
                        Text(tip.price)
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeCard(notice: TipNotice) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (notice) {
        TipNotice.THANKS -> colors.primaryContainer to colors.onPrimaryContainer
        TipNotice.PENDING -> colors.secondaryContainer to colors.onSecondaryContainer
        TipNotice.FAILED -> colors.errorContainer to colors.onErrorContainer
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content)
    ) {
        Text(
            stringResource(
                when (notice) {
                    TipNotice.THANKS -> R.string.support_thanks
                    TipNotice.PENDING -> R.string.support_pending
                    TipNotice.FAILED -> R.string.support_failed
                }
            ),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(16.dp)
        )
    }
}

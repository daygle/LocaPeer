package com.locapeer.messaging

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import com.locapeer.ui.theme.locaPeerTopAppBarColors

/** Asks which contact or circle gets what another app shared. Nothing is sent from here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareTargetScreen(
    onOpenChat: (String) -> Unit,
    onOpenCircle: (String) -> Unit,
    onCancel: () -> Unit,
    vm: MessagingViewModel = hiltViewModel()
) {
    val targets by vm.shareTargets.collectAsStateWithLifecycle()
    val cancel = { vm.drafts.discardShared(); onCancel() }
    BackHandler(onBack = cancel)
    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(stringResource(R.string.share_to_title)) },
                navigationIcon = {
                    IconButton(onClick = cancel) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        // Null until loaded, so the empty text doesn't flash first.
        val (peers, circles) = targets ?: return@Scaffold
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (peers.isEmpty() && circles.isEmpty()) {
                item { ListItem { Text(stringResource(R.string.share_to_empty)) } }
            }
            items(circles, key = { "circle:${it.id}" }) { circle ->
                TargetRow(circle.name, Icons.Default.Group) {
                    vm.drafts.assignShared(circle.id)
                    onOpenCircle(circle.id)
                }
            }
            items(peers, key = { "peer:${it.deviceId}" }) { peer ->
                TargetRow(
                    peer.displayName.ifBlank { stringResource(R.string.fallback_unknown) },
                    Icons.Default.Person
                ) {
                    vm.drafts.assignShared(peer.deviceId)
                    onOpenChat(peer.deviceId)
                }
            }
        }
    }
}

@Composable
private fun TargetRow(name: String, icon: ImageVector, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = { Icon(icon, contentDescription = null) }
    ) { Text(name) }
}

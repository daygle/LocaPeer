package com.locapeer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.locapeer.R
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomizeNavScreen(
    prefs: AppPreferences,
    onNavigateBack: () -> Unit
) {
    val settings by prefs.settings.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()

    // Build ordered list with visible flag. Map is always visible and pinned first.
    val currentIds = settings?.navTabIds ?: DEFAULT_NAV_TAB_IDS

    // State: ordered list of (Screen, visible). Built once the saved tabs are loaded and then only
    // changed here: rebuilding it on every save would undo a tap made while saving.
    val items = remember(settings != null) {
        val visibleSet = currentIds.toSet()
        // Start with the user's saved order for visible items
        val orderedVisible = currentIds.mapNotNull { SCREEN_BY_ROUTE[it] }
        // Append any screens not currently in the list as hidden
        val hidden = ALL_NAV_SCREENS.filter { it.route !in visibleSet }
        (orderedVisible + hidden).map { it to (it.route in visibleSet) }.toMutableStateList()
    }

    val visibleCount = items.count { it.second }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = locaPeerTopAppBarColors(),
                title = { Text(stringResource(R.string.settings_customize_nav)) },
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
            Text(
                stringResource(R.string.customize_nav_intro),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )

            LazyColumn(modifier = Modifier.weight(1f)) {
                itemsIndexed(items, key = { _, item -> item.first.route }) { index, (screen, visible) ->
                    val isMap = screen.route == Screen.Map.route
                    // Map stays pinned at the top; no other tab can move above it.
                    val canMoveUp = index > 0 && items[index - 1].first.route != Screen.Map.route
                    // Disable unchecking if it's the last visible non-Map item (need ≥2 total)
                    val canToggle = !isMap && !(visible && visibleCount <= 2)

                    ListItem(
                        leadingContent = {
                            Icon(screen.icon, contentDescription = null)
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // Up/down only for non-Map visible items
                                if (!isMap) {
                                    IconButton(
                                        onClick = {
                                            if (canMoveUp) {
                                                val tmp = items[index]
                                                items[index] = items[index - 1]
                                                items[index - 1] = tmp
                                                persist(items, prefs, scope)
                                            }
                                        },
                                        enabled = canMoveUp
                                    ) {
                                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.customize_cd_move_up), modifier = Modifier.size(20.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            if (index < items.size - 1) {
                                                val tmp = items[index]
                                                items[index] = items[index + 1]
                                                items[index + 1] = tmp
                                                persist(items, prefs, scope)
                                            }
                                        },
                                        enabled = index < items.size - 1
                                    ) {
                                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.customize_cd_move_down), modifier = Modifier.size(20.dp))
                                    }
                                } else {
                                    // Placeholder width so Map row aligns with others
                                    Spacer(Modifier.width(96.dp))
                                }

                                Switch(
                                    checked = visible || isMap,
                                    onCheckedChange = { checked ->
                                        if (canToggle) {
                                            items[index] = screen to checked
                                            persist(items, prefs, scope)
                                        }
                                    },
                                    // The Map tab is always shown: its switch reads "on" but is shown
                                    // disabled, since a tap could never turn it off.
                                    enabled = canToggle
                                )
                            }
                        }
                    ) {
                        Text(
                            navTabLabel(screen.route),
                            fontWeight = if (isMap) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                    HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
                }
            }
        }
    }
}

private fun persist(
    items: List<Pair<Screen, Boolean>>,
    prefs: AppPreferences,
    scope: kotlinx.coroutines.CoroutineScope
) {
    val ids = items.filter { it.second }.map { it.first.route }
    // Started at once and not cancelled, so the last tap is saved even when the screen closes.
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        withContext(NonCancellable) { prefs.setNavTabIds(ids) }
    }
}

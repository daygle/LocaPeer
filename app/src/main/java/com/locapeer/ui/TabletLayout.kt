package com.locapeer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.locapeer.R

/** How the app is laid out in its window. Phones, either way up, have neither of these. */
internal data class WindowLayout(
    /** The main menu is at the side instead of along the bottom. */
    val sideMenu: Boolean,
    /** A list stays on screen beside what is opened from it. */
    val twoPanes: Boolean
)

internal fun windowLayout(width: Dp, height: Dp): WindowLayout {
    // A phone on its side is wide enough, but too low for the menu's items under each other.
    val tablet = width >= 600.dp && height >= 480.dp
    return WindowLayout(sideMenu = tablet, twoPanes = tablet && width >= 840.dp)
}

/** For the window rather than the device, so split screen and unfolding a phone count too. */
@Composable
internal fun currentWindowLayout(): WindowLayout =
    LocalWindowInfo.current.containerDpSize.let { windowLayout(it.width, it.height) }

/** The widest a chat bubble gets. */
@Composable
internal fun maxBubbleWidth(): Dp = if (currentWindowLayout().sideMenu) 440.dp else 280.dp

internal val LIST_PANE_WIDTH = 360.dp

/** The lists that stay on screen beside what is opened from them, where there is room. */
internal enum class ListPane(val screen: Screen) {
    MESSAGES(Screen.Messages),
    CONTACTS(Screen.Contacts),
    SETTINGS(Screen.Settings)
}

/**
 * The list to show beside [route], a destination's route without its query. Some screens are opened
 * from several places; those keep the list they were opened from, [previous].
 */
internal fun listPaneFor(route: String?, previous: ListPane?): ListPane? = when {
    route == null -> previous
    route == Screen.Messages.route || route == "circle-edit" ||
        route.startsWith("chat/") || route.startsWith("groupchat/") -> ListPane.MESSAGES
    route == Screen.Contacts.route || route == "pending-requests" || route == "share-request" ||
        route.startsWith("peer-sharing/") -> ListPane.CONTACTS
    route == "geofences" || route == "schedule" || route == "history-report" -> previous
    route == Screen.Settings.route || route.startsWith("settings/") ||
        route in SETTINGS_DETAIL_ROUTES -> ListPane.SETTINGS
    else -> null
}

/**
 * [listPaneFor] the open screen, the back stack entry [entryId]. An entry that took its list from
 * the screen before it keeps that list: its section can be left and come back to from another one.
 */
@Composable
internal fun rememberListPane(entryId: String?, route: String?): ListPane? {
    var last by rememberSaveable { mutableStateOf<ListPane?>(null) }
    val kept = rememberSaveable { HashMap<String, ListPane>() }
    val pane = kept[entryId] ?: listPaneFor(route, last)
    SideEffect {
        last = pane
        if (entryId != null && pane != null && listPaneFor(route, null) == null) kept[entryId] = pane
    }
    return pane
}

/** The row of the settings list that leads to [route], a destination's route without its query. */
internal fun settingsRowFor(route: String?): String? = when (route) {
    "schedule" -> "settings/location"
    "notification-history" -> "settings/notifications"
    "permissions" -> "settings/security"
    "customize-nav" -> "settings/appearance"
    "relays", "queued-messages" -> "settings/connection"
    "open-source-licences" -> "about"
    else -> route
}

/**
 * Opens [route] beside the list [listRoute], in place of what was open there, so that Back leaves
 * the list's screens instead of walking through every row that was looked at.
 */
internal fun NavController.openBeside(listRoute: String, route: String) {
    val listIsOpen = try {
        getBackStackEntry(listRoute)
        true
    } catch (_: IllegalArgumentException) {
        false // A chat opened from the map, say: the list is only there as a pane.
    }
    val open = currentDestination?.id
    navigate(route) {
        if (listIsOpen) popUpTo(listRoute)
        else if (open != null) popUpTo(open) { inclusive = true }
    }
}

/**
 * The menu around [content]: [bottomMenu], or [sideMenu] where [currentWindowLayout] says so. Where
 * there is room for two panes, [list] stays on screen beside [content] for the whole of its [pane].
 */
@Composable
internal fun AppFrame(
    bottomMenu: @Composable () -> Unit,
    sideMenu: @Composable () -> Unit,
    pane: ListPane?,
    list: @Composable (ListPane) -> Unit,
    content: @Composable (Modifier) -> Unit
) {
    val layout = currentWindowLayout()
    val shownPane = pane.takeIf { layout.twoPanes }
    // The lists' ViewModels outlive a visit to another section here, so what they show must too:
    // a search that is still in force needs its search field.
    val listStates = rememberSaveableStateHolder()
    Scaffold(bottomBar = { if (!layout.sideMenu) bottomMenu() }) { padding ->
        // Apply (and consume) only the bottom padding: screens draw their own top bars
        // under the status bar, and consuming the bottom inset stops nested Scaffolds
        // (e.g. the history screen) from re-adding it as a white gap above the nav bar.
        val bottomPadding = padding.calculateBottomPadding()
        Row {
            if (layout.sideMenu) sideMenu()
            Box(
                Modifier
                    // Screens slide while they change, and must not do so over the menu.
                    .clipToBounds()
                    .padding(bottom = bottomPadding)
                    .consumeWindowInsets(PaddingValues(bottom = bottomPadding))
                    .then(
                        if (layout.sideMenu) {
                            Modifier.consumeWindowInsets(NavigationRailDefaults.windowInsets.only(WindowInsetsSides.Start))
                        } else Modifier
                    )
            ) {
                content(Modifier.padding(start = if (shownPane != null) LIST_PANE_WIDTH else 0.dp))
                // After the content, so that Back ends a selection in the list before it closes a screen.
                if (shownPane != null) {
                    Row(Modifier.width(LIST_PANE_WIDTH).fillMaxHeight()) {
                        Box(Modifier.weight(1f)) {
                            listStates.SaveableStateProvider(shownPane) { list(shownPane) }
                        }
                        VerticalDivider()
                    }
                }
            }
        }
    }
}

/** The main menu at the side of the window. */
@Composable
internal fun SideMenu(items: List<Screen>, selected: String?, onSelect: (Screen) -> Unit) {
    NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
        ) {
            items.forEach { screen ->
                NavigationRailItem(
                    selected = selected == screen.route,
                    onClick = { onSelect(screen) },
                    // The label below says it already.
                    icon = { Icon(screen.icon, contentDescription = null) },
                    label = {
                        Text(
                            navTabLabel(screen.route),
                            style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center
                        )
                    }
                )
            }
        }
    }
}

/** Fills the space beside a list while nothing is opened from it. */
@Composable
internal fun NothingOpen(pane: ListPane) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
        ) {
            Icon(
                pane.screen.icon,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.outline
            )
            Text(
                stringResource(
                    when (pane) {
                        ListPane.MESSAGES -> R.string.pane_choose_chat
                        ListPane.CONTACTS -> R.string.pane_choose_contact
                        ListPane.SETTINGS -> R.string.pane_choose_setting
                    }
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

package com.locapeer.ui

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import android.net.Uri
import com.locapeer.R
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.locapeer.NavTarget
import com.locapeer.about.AboutScreen
import com.locapeer.about.OpenSourceLicencesScreen
import com.locapeer.support.SupportScreen
import com.locapeer.geofence.GeofenceListScreen
import com.locapeer.invite.IncomingShareRequestScreen
import com.locapeer.invite.InviteScreen
import com.locapeer.invite.PendingRequestsScreen
import com.locapeer.map.MapScreen
import com.locapeer.messaging.ChatScreen
import com.locapeer.messaging.ShareTargetScreen
import com.locapeer.messaging.ConversationListScreen
import com.locapeer.history.HistoryReportScreen
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppearanceSettingsScreen
import com.locapeer.settings.BackupSettingsScreen
import com.locapeer.settings.LanguageSettingsScreen
import com.locapeer.settings.ConnectionSettingsScreen
import com.locapeer.settings.QueuedMessagesScreen
import com.locapeer.settings.LocationSettingsScreen
import com.locapeer.settings.MapSettingsScreen
import com.locapeer.settings.PermissionsScreen
import com.locapeer.settings.NotificationSettingsScreen
import com.locapeer.settings.PrivacySettingsScreen
import com.locapeer.settings.RelaySettingsScreen
import com.locapeer.settings.RetentionSettingsScreen
import com.locapeer.settings.SecuritySettingsScreen
import com.locapeer.settings.SettingsScreen
import com.locapeer.settings.LocalSettingsAccessSession
import com.locapeer.settings.SettingsAccessSession
import com.locapeer.settings.SettingsLocked
import com.locapeer.settings.UnitsDisplaySettingsScreen
import com.locapeer.contacts.ContactsScreen
import com.locapeer.circles.CircleEditScreen
import com.locapeer.circles.GroupChatScreen
import com.locapeer.sharing.PeerSharingScreen
import com.locapeer.sharing.PeerSharingControlsScreen
import com.locapeer.sharing.PeerPrivacyScreen
import com.locapeer.sharing.PeerSafetyAlertsScreen
import com.locapeer.sharing.PeerSecurityScreen
import com.locapeer.sharing.PeerMessagingScreen
import com.locapeer.sharing.PeerRetentionScreen
import com.locapeer.sharing.ScheduleScreen

sealed class Screen(val route: String, @StringRes val labelRes: Int, val icon: ImageVector) {
    object Map      : Screen("map",          R.string.tab_map,      Icons.Default.Map)
    object Messages : Screen("messages",     R.string.tab_messages, Icons.AutoMirrored.Filled.Message)
    object Contacts : Screen("contacts",     R.string.tab_contacts, Icons.Default.People)
    object Invite   : Screen("invite",       R.string.contacts_cd_qr_invite, Icons.Default.QrCode)
    object Settings : Screen("settings",     R.string.tab_settings, Icons.Default.Settings)
    object History  : Screen("history-tab",  R.string.tab_history,  Icons.Default.History)
}

/** All tabs that can appear in the bottom nav, in their canonical order. */
val ALL_NAV_SCREENS: List<Screen> = listOf(
    Screen.Map,
    Screen.Messages,
    Screen.Contacts,
    Screen.Invite,
    Screen.Settings,
    Screen.History
)

/**
 * Default ordered tab ids shown before the user customizes the nav bar. Shared by
 * [AppPreferences] (fresh-install default), the bottom nav bar and the nav customizer,
 * so the fallback can't drift between them. Order is user-facing and deliberate
 * (History sits third, not last as in [ALL_NAV_SCREENS]); derived from [Screen] routes
 * so a route rename propagates automatically.
 */
internal val DEFAULT_NAV_TAB_IDS: List<String> = listOf(
    Screen.Map.route,
    Screen.Messages.route,
    Screen.History.route,
    Screen.Contacts.route,
    Screen.Invite.route,
    Screen.Settings.route
)

/** Route-id → tab lookup. Single source of truth for resolving a saved tab id to a [Screen]. */
internal val SCREEN_BY_ROUTE: Map<String, Screen> = ALL_NAV_SCREENS.associateBy { it.route }

/**
 * Localized bottom-navigation label for a tab route id. Shared by the nav bar, Settings'
 * start-page picker and the nav customizer so every tab name renders identically; unknown
 * ids fall back to a capitalized copy of the id.
 */
@Composable
internal fun navTabLabel(routeId: String): String =
    SCREEN_BY_ROUTE[routeId]?.let { stringResource(it.labelRes) }
        ?: routeId.replaceFirstChar { it.uppercaseChar() }

internal val SETTINGS_DETAIL_ROUTES = setOf(
    "about",
    "open-source-licences",
    "support",
    "permissions",
    "customize-nav",
    "relays",
    "queued-messages",
    "notification-history",
    "geofences",
    "schedule"
)

private val fadeEnter = fadeIn(tween(220))
private val fadeExit = fadeOut(tween(180))
private val slideEnter = slideInHorizontally(tween(280)) { it / 3 } + fadeIn(tween(280))
private val slideExit = slideOutHorizontally(tween(250)) { -it / 3 } + fadeOut(tween(250))
private val slidePopEnter = slideInHorizontally(tween(280)) { -it / 3 } + fadeIn(tween(280))
private val slidePopExit = slideOutHorizontally(tween(250)) { it / 3 } + fadeOut(tween(250))

@Composable
fun LocaPeerNavHost(
    initialNavTarget: NavTarget? = null,
    onNavTargetConsumed: () -> Unit = {},
    prefs: AppPreferences
) {
    val loadedSettings by prefs.settings.collectAsStateWithLifecycle(initialValue = null)
    // Nothing is built until the settings are read. The start tab is part of the navigation graph,
    // and replacing the graph closes every open screen: with a start tab other than Map, the chat
    // a notification had just opened was closed again as soon as the settings arrived.
    val settings = loadedSettings ?: return
    // A peer with no name still needs a title, and every screen shows the same word for it.
    // Read here because route building happens in plain lambdas, not composables.
    val unnamedPeer = stringResource(R.string.fallback_unknown)
    val navController = rememberNavController()
    val backstackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backstackEntry?.destination?.route

    val bottomNavItems = remember(settings.navTabIds) {
        // Map is always present and pinned to the first position.
        val ordered = settings.navTabIds.mapNotNull { SCREEN_BY_ROUTE[it] }
        listOf(Screen.Map) + ordered.filterNot { it.route == Screen.Map.route }
    }

    val startDestination = remember(settings.startRoute, bottomNavItems) {
        val preferred = settings.startRoute
        // Fall back to Map if the preferred start tab is no longer active
        if (bottomNavItems.any { it.route == preferred }) preferred else Screen.Map.route
    }

    val baseRoute = currentRoute?.substringBefore('?')
    // Read through a state, like settingsAccess below: a value in the graph's lambdas would replace the
    // graph when it changes, which closes every open screen.
    val layout by rememberUpdatedState(currentWindowLayout())
    val pane = rememberListPane(backstackEntry?.id, baseRoute)
    val inSettings = baseRoute == Screen.Settings.route || baseRoute?.startsWith("settings/") == true ||
        baseRoute in SETTINGS_DETAIL_ROUTES ||
        // Location history opened from the settings leaves their list on screen.
        (layout.twoPanes && pane == ListPane.SETTINGS)
    val session = remember(inSettings, settings.supervisionActive, settings.supervisorPubkey) {
        SettingsAccessSession()
    }
    val settingsAccess by rememberUpdatedState(session)
    // Keep the primary navigation available while drilling through user and peer settings. These
    // screens are still part of the settings flow, and hiding the nav leaves users forced to back
    // out to the landing page before switching to another primary section. Detail flows elsewhere
    // (chat, history reports, etc.) retain their focused full-screen layout.
    val showBottomBar = bottomNavItems.any { baseRoute == it.route } ||
        baseRoute in SETTINGS_DETAIL_ROUTES ||
        baseRoute?.startsWith("settings/") == true ||
        baseRoute?.startsWith("peer-sharing/") == true

    fun openTab(screen: Screen) = navController.navigate(screen.route) {
        popUpTo(startDestination) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }

    // Deep-link from notification. MainActivity is exported and the locapeer:// scheme is
    // BROWSABLE, so every value here may come from another app or a web page: encode each
    // dynamic segment (an embedded '/', '?' or '&' must not reshape the route) and treat a
    // route that still fails to resolve as ignorable rather than letting navigate() crash.
    LaunchedEffect(initialNavTarget) {
        val target = initialNavTarget ?: return@LaunchedEffect
        try {
            when (target.route) {
                "chat" -> {
                    val peerId = target.peerId ?: return@LaunchedEffect
                    navController.navigate("chat/${Uri.encode(peerId)}")
                }
                "groupchat" -> {
                    // peerId carries the circle id (see MainActivity.handleIntent). Opening the
                    // group thread keeps a tapped circle message - and any reply - inside the circle.
                    val circleId = target.peerId ?: return@LaunchedEffect
                    navController.navigate("groupchat/${Uri.encode(circleId)}")
                }
                "map" -> {
                    val peerId = target.peerId
                    if (peerId != null) {
                        // Same one-target, one-entry rule as the other "show on map" callers:
                        // replace any map already on the stack instead of pushing a second one.
                        navController.navigate("${Screen.Map.route}?peerId=${Uri.encode(peerId)}") {
                            popUpTo(Screen.Map.route) { inclusive = true }
                        }
                    } else {
                        navController.navigate(Screen.Map.route) {
                            popUpTo(Screen.Map.route) { inclusive = true }
                        }
                    }
                }
                "scan" -> {
                    val data = target.peerId ?: ""
                    navController.navigate("${Screen.Invite.route}?inviteData=${Uri.encode(data)}")
                }
                "share-request" -> {
                    val pubkey = Uri.encode(target.peerId ?: return@LaunchedEffect)
                    navController.navigate("share-request?pubkey=$pubkey")
                }
                "share-to" -> navController.navigate("share-to") { launchSingleTop = true }
                "contacts" -> navController.navigate(Screen.Contacts.route)
                "settings" -> navController.navigate(Screen.Settings.route)
                "permissions" -> navController.navigate("permissions") { launchSingleTop = true }
            }
        } catch (e: IllegalArgumentException) {
            android.util.Log.w("Navigation", "Ignoring unresolvable deep link to ${target.route}", e)
        } finally {
            onNavTargetConsumed()
        }
    }

    val openArguments = backstackEntry?.arguments
    AppFrame(
        bottomMenu = {
            if (showBottomBar) {
                NavigationBar {
                    bottomNavItems.forEach { screen ->
                        NavigationBarItem(
                            selected = currentRoute?.substringBefore('?') == screen.route,
                            onClick = { openTab(screen) },
                            icon = { Icon(screen.icon, contentDescription = navTabLabel(screen.route)) },
                            label = { Text(navTabLabel(screen.route), style = MaterialTheme.typography.labelMedium) }
                        )
                    }
                }
            }
        },
        sideMenu = {
            val selected = pane?.screen?.route ?: baseRoute
            SideMenu(bottomNavItems, selected) { screen ->
                // Pressing the section that is already open closes what is open beside its list.
                val closed = screen.route == selected && screen.route != baseRoute &&
                    navController.popBackStack(screen.route, inclusive = false)
                if (!closed) openTab(screen)
            }
        },
        pane = pane,
        list = { shown ->
            when (shown) {
                ListPane.MESSAGES -> MessagesList(
                    navController,
                    beside = true,
                    openId = openArguments?.getString("peerId") ?: openArguments?.getString("circleId")
                )
                ListPane.CONTACTS -> ContactsList(
                    navController,
                    unnamedPeer,
                    onInvite = { openTab(Screen.Invite) },
                    beside = true,
                    openId = openArguments?.getString("peerId")
                )
                ListPane.SETTINGS -> CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    SettingsList(navController, unnamedPeer, beside = true, openRoute = settingsRowFor(baseRoute))
                }
            }
        }
    ) { modifier ->
        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = modifier,
            enterTransition = { fadeEnter },
            exitTransition = { fadeExit },
            popEnterTransition = { fadeEnter },
            popExitTransition = { fadeExit }
        ) {
            composable(
                route = "${Screen.Map.route}?lat={lat}&lng={lng}&peerId={peerId}",
                arguments = listOf(
                    navArgument("lat") { type = NavType.StringType; nullable = true; defaultValue = null },
                    navArgument("lng") { type = NavType.StringType; nullable = true; defaultValue = null },
                    navArgument("peerId") { type = NavType.StringType; nullable = true; defaultValue = null }
                )
            ) {
                MapScreen(
                    onNavigateToChat = { peerId, _ ->
                        navController.navigate("chat/${Uri.encode(peerId)}")
                    },
                    onNavigateToHistory = { peerId ->
                        navController.navigate("history-report?peerId=$peerId")
                    },
                    onEditGeofence = { areaId ->
                        navController.navigate("geofences?areaId=$areaId")
                    },
                    onOpenLocationSharing = { navController.navigate("settings/location") }
                )
            }
            composable(Screen.Messages.route) {
                if (layout.twoPanes) NothingOpen(ListPane.MESSAGES)
                else MessagesList(navController)
            }
            composable(Screen.Contacts.route) {
                if (layout.twoPanes) NothingOpen(ListPane.CONTACTS)
                else ContactsList(navController, unnamedPeer, onInvite = { openTab(Screen.Invite) })
            }
            composable(
                route = "${Screen.Invite.route}?inviteData={inviteData}",
                arguments = listOf(navArgument("inviteData") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                })
            ) { entry ->
                InviteScreen(
                    onNavigateBack = { navController.popBackStack() },
                    inviteData = entry.arguments?.getString("inviteData")
                )
            }
            composable(Screen.Settings.route) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    if (layout.twoPanes) NothingOpen(ListPane.SETTINGS)
                    else SettingsList(navController, unnamedPeer)
                }
            }
            composable(
                "settings/location",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    LocationSettingsScreen(
                        onNavigateBack = { navController.popBackStack() },
                        onNavigateToGlobalSchedule = { navController.navigate("schedule?scope=global") },
                    )
                }
            }
            composable(
                "settings/privacy",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    PrivacySettingsScreen(
                        onNavigateBack = { navController.popBackStack() }
                    )
                }
            }
            composable(
                "settings/notifications",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    NotificationSettingsScreen(
                        onNavigateBack = { navController.popBackStack() },
                        onNavigateToHistory = { navController.navigate("notification-history") }
                    )
                }
            }
            composable(
                "settings/security",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    SecuritySettingsScreen(
                        onNavigateBack = { navController.popBackStack() },
                        onNavigateToPermissions = { navController.navigate("permissions") },
                    )
                }
            }
            composable(
                "settings/map",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    MapSettingsScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "settings/units",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    UnitsDisplaySettingsScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "settings/retention",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    RetentionSettingsScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "settings/appearance",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    AppearanceSettingsScreen(
                        onNavigateBack = { navController.popBackStack() },
                        onNavigateToCustomizeNav = { navController.navigate("customize-nav") },
                    )
                }
            }
            composable(
                "settings/language",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    LanguageSettingsScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "settings/connection",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    ConnectionSettingsScreen(
                        onNavigateBack = { navController.popBackStack() },
                        onNavigateToRelays = { navController.navigate("relays") },
                        onNavigateToQueuedMessages = { navController.navigate("queued-messages") },
                    )
                }
            }
            composable(
                "notification-history",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                SettingsLocked(settingsAccess, onNavigateBack = { navController.popBackStack() }) {
                    com.locapeer.notifications.NotificationHistoryScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "queued-messages",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                SettingsLocked(settingsAccess, onNavigateBack = { navController.popBackStack() }) {
                    QueuedMessagesScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "settings/backup",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                CompositionLocalProvider(LocalSettingsAccessSession provides settingsAccess) {
                    BackupSettingsScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "permissions",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                // Not locked: the "sharing stopped" notice opens this, and a permission taken away
                // must be fixable without waiting for the supervisor.
                PermissionsScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable(
                route = "chat/{peerId}?messageId={messageId}",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("messageId") { type = NavType.StringType; nullable = true; defaultValue = null }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                ChatScreen(
                    peerId = entry.arguments?.getString("peerId") ?: "",
                    openMessageId = entry.arguments?.getString("messageId"),
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToMap = { lat, lng ->
                        // New map entry so the target is delivered: a launchSingleTop reuse keeps
                        // the existing entry's old arguments, leaving the camera on the Starting
                        // Point setting. Popping the previous map keeps one map on the stack.
                        navController.navigate("${Screen.Map.route}?lat=$lat&lng=$lng") {
                            popUpTo(Screen.Map.route) { inclusive = true }
                        }
                    }
                )
            }
            composable(
                route = "circle-edit?circleId={circleId}",
                arguments = listOf(navArgument("circleId") { type = NavType.StringType; nullable = true; defaultValue = null }),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                CircleEditScreen(
                    circleId = entry.arguments?.getString("circleId"),
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "groupchat/{circleId}?messageId={messageId}",
                arguments = listOf(
                    navArgument("circleId") { type = NavType.StringType },
                    navArgument("messageId") { type = NavType.StringType; nullable = true; defaultValue = null }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                GroupChatScreen(
                    circleId = entry.arguments?.getString("circleId") ?: "",
                    openMessageId = entry.arguments?.getString("messageId"),
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToMap = { lat, lng ->
                        // New map entry so the target is delivered: a launchSingleTop reuse keeps
                        // the existing entry's old arguments, leaving the camera on the Starting
                        // Point setting. Popping the previous map keeps one map on the stack.
                        navController.navigate("${Screen.Map.route}?lat=$lat&lng=$lng") {
                            popUpTo(Screen.Map.route) { inclusive = true }
                        }
                    },
                    onManageMembers = { circleId -> navController.navigate("circle-edit?circleId=$circleId") }
                )
            }
            composable(
                "geofences?peerId={peerId}&areaId={areaId}",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType; nullable = true; defaultValue = null },
                    navArgument("areaId") { type = NavType.StringType; nullable = true; defaultValue = null }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                GeofenceListScreen(
                    peerId = entry.arguments?.getString("peerId"),
                    initialAreaId = entry.arguments?.getString("areaId"),
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                "history-report?peerId={peerId}",
                arguments = listOf(navArgument("peerId") { type = NavType.StringType; nullable = true; defaultValue = null }),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                HistoryReportScreen(
                    peerId = entry.arguments?.getString("peerId"),
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(Screen.History.route) {
                HistoryReportScreen(isOwnHistoryMode = true, onNavigateBack = null)
            }
            composable(
                "about",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                AboutScreen(
                    onNavigateBack = { navController.popBackStack() },
                    versionName = com.locapeer.BuildConfig.VERSION_NAME,
                    versionCode = com.locapeer.BuildConfig.VERSION_CODE,
                    onOpenLicences = { navController.navigate("open-source-licences") }
                )
            }
            composable(
                "support",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                SupportScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable(
                "open-source-licences",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                OpenSourceLicencesScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                val encodedName = Uri.encode(peerName)
                PeerSharingScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToControls = {
                        navController.navigate("peer-sharing/$peerId/$encodedName/controls")
                    },
                    onNavigateToPrivacy = {
                        navController.navigate("peer-sharing/$peerId/$encodedName/privacy")
                    },
                    onNavigateToAlerts = {
                        navController.navigate("peer-sharing/$peerId/$encodedName/alerts")
                    },
                    onNavigateToSecurity = {
                        navController.navigate("peer-sharing/$peerId/$encodedName/security")
                    },
                    onNavigateToGeofences = {
                        navController.navigate("geofences?peerId=$peerId")
                    },
                    onNavigateToLocationHistory = {
                        navController.navigate("history-report?peerId=$peerId")
                    },
                    onNavigateToMessaging = {
                        navController.navigate("peer-sharing/$peerId/$encodedName/messaging")
                    },
                    onNavigateToRetention = {
                        navController.navigate("peer-sharing/$peerId/$encodedName/retention")
                    }
                )
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}/controls",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                PeerSharingControlsScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToSchedule = {
                        navController.navigate("schedule?scope=peer&peerId=$peerId&peerName=${Uri.encode(peerName)}")
                    }
                )
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}/privacy",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                PeerPrivacyScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}/alerts",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                PeerSafetyAlertsScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}/security",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                PeerSecurityScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}/messaging",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                PeerMessagingScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "peer-sharing/{peerId}/{peerName}/retention",
                arguments = listOf(
                    navArgument("peerId") { type = NavType.StringType },
                    navArgument("peerName") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                val peerId = entry.arguments?.getString("peerId") ?: ""
                val peerName = entry.arguments?.getString("peerName") ?: ""
                PeerRetentionScreen(
                    peerId = peerId,
                    peerName = peerName,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "schedule?scope={scope}&peerId={peerId}&peerName={peerName}",
                arguments = listOf(
                    navArgument("scope") { type = NavType.StringType; defaultValue = "global" },
                    navArgument("peerId") { type = NavType.StringType; defaultValue = "" },
                    navArgument("peerName") { type = NavType.StringType; defaultValue = "" }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                ScheduleScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable(
                "customize-nav",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                SettingsLocked(settingsAccess, onNavigateBack = { navController.popBackStack() }) {
                    CustomizeNavScreen(
                        prefs = prefs,
                        onNavigateBack = { navController.popBackStack() }
                    )
                }
            }
            composable(
                "relays",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                SettingsLocked(settingsAccess, onNavigateBack = { navController.popBackStack() }) {
                    RelaySettingsScreen(onNavigateBack = { navController.popBackStack() })
                }
            }
            composable(
                "pending-requests",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                PendingRequestsScreen(
                    onNavigateBack = { navController.popBackStack() },
                    onOpenRequest = { pubkey ->
                        navController.navigate("share-request?pubkey=${Uri.encode(pubkey)}")
                    }
                )
            }
            composable(
                route = "share-to",
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) {
                // The chosen chat replaces this screen, so Back doesn't return to the question.
                fun open(route: String) = navController.navigate(route) {
                    popUpTo("share-to") { inclusive = true }
                }
                ShareTargetScreen(
                    onOpenChat = { open("chat/${Uri.encode(it)}") },
                    onOpenCircle = { open("groupchat/${Uri.encode(it)}") },
                    onCancel = { navController.popBackStack() }
                )
            }
            composable(
                // Only the key travels in the route: IncomingShareRequestScreen loads the stored
                // request itself, so a deep link cannot supply a misleading name or role.
                route = "share-request?pubkey={pubkey}",
                arguments = listOf(
                    navArgument("pubkey") { type = NavType.StringType }
                ),
                enterTransition = { slideEnter },
                exitTransition = { slideExit },
                popEnterTransition = { slidePopEnter },
                popExitTransition = { slidePopExit }
            ) { entry ->
                IncomingShareRequestScreen(
                    senderPubkey = entry.arguments?.getString("pubkey") ?: "",
                    onDone = { navController.popBackStack() }
                )
            }
        }
    }
}

/**
 * The chats and circles: a screen of its own, or [beside] the chat that is open, [openId].
 */
@Composable
private fun MessagesList(navController: NavController, beside: Boolean = false, openId: String? = null) {
    fun open(route: String) =
        if (beside) navController.openBeside(Screen.Messages.route, route) else navController.navigate(route)
    ConversationListScreen(
        onOpenChat = { peerId, _ -> if (peerId != openId) open("chat/${Uri.encode(peerId)}") },
        onOpenGroup = { circleId -> if (circleId != openId) open("groupchat/${Uri.encode(circleId)}") },
        onCreateCircle = { open("circle-edit") },
        onOpenMessage = { hit ->
            val route = if (hit.isCircle) "groupchat" else "chat"
            open("$route/${Uri.encode(hit.message.peerId)}?messageId=${Uri.encode(hit.message.id)}")
        },
        openId = openId
    )
}

/** The contacts: a screen of its own, or [beside] the settings of the contact [openId]. */
@Composable
private fun ContactsList(
    navController: NavController,
    unnamedPeer: String,
    onInvite: () -> Unit,
    beside: Boolean = false,
    openId: String? = null
) {
    fun open(route: String) =
        if (beside) navController.openBeside(Screen.Contacts.route, route) else navController.navigate(route)
    ContactsScreen(
        onNavigateToChat = { peerId, _ -> navController.navigate("chat/${Uri.encode(peerId)}") },
        onNavigateToMap = { peerId ->
            // Switch to the map as a new entry, dropping the previous one so the back
            // stack still never walks Map -> Contacts -> Map. Reusing the map entry
            // (launchSingleTop) keeps that entry's original arguments - and its
            // ViewModel - so the peerId below never became the map's target and the
            // camera stayed on the Starting Point setting instead of the contact.
            navController.navigate("${Screen.Map.route}?peerId=${Uri.encode(peerId)}") {
                popUpTo(Screen.Map.route) { inclusive = true }
            }
        },
        onNavigateToSharingSettings = { peerId, peerName ->
            open("peer-sharing/$peerId/${Uri.encode(peerName.ifBlank { unnamedPeer })}")
        },
        onNavigateToPendingRequests = { open("pending-requests") },
        onNavigateToHistory = { peerId -> open("history-report?peerId=$peerId") },
        onNavigateToInvite = onInvite,
        openId = openId,
        onOpenContactRemoved = {
            if (!navController.popBackStack(Screen.Contacts.route, inclusive = false)) navController.popBackStack()
        }
    )
}

/** The settings: a screen of its own, or [beside] the section that is open, [openRoute]. */
@Composable
private fun SettingsList(
    navController: NavController,
    unnamedPeer: String,
    beside: Boolean = false,
    openRoute: String? = null
) {
    fun open(route: String) =
        if (beside) navController.openBeside(Screen.Settings.route, route) else navController.navigate(route)
    SettingsScreen(
        onNavigateToPeerSharing = { peerId, peerName ->
            navController.navigate("peer-sharing/$peerId/${Uri.encode(peerName.ifBlank { unnamedPeer })}")
        },
        onNavigateToAbout = { open("about") },
        onNavigateToSupport = { open("support") },
        onNavigateToLocation = { open("settings/location") },
        onNavigateToLocationHistory = { pubkeyHex -> open("history-report?peerId=$pubkeyHex") },
        onNavigateToGeofences = { open("geofences") },
        onNavigateToPrivacy = { open("settings/privacy") },
        onNavigateToNotifications = { open("settings/notifications") },
        onNavigateToSecurity = { open("settings/security") },
        onNavigateToMap = { open("settings/map") },
        onNavigateToUnits = { open("settings/units") },
        onNavigateToRetention = { open("settings/retention") },
        onNavigateToAppearance = { open("settings/appearance") },
        onNavigateToLanguage = { open("settings/language") },
        onNavigateToConnection = { open("settings/connection") },
        onNavigateToBackup = { open("settings/backup") },
        openRoute = openRoute
    )
}

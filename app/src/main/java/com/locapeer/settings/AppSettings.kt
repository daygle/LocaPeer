package com.locapeer.settings

import androidx.datastore.preferences.core.Preferences
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.toSharingRules
import com.locapeer.ui.ALL_NAV_SCREENS
import com.locapeer.ui.DEFAULT_NAV_TAB_IDS
import com.locapeer.util.normalizeEmoji
import com.locapeer.util.normalizeHexColor
import kotlinx.coroutines.flow.map

/** Preserve insertion order and nonblank values exactly as stored. */
internal fun parsePreferenceSet(raw: String): MutableSet<String> =
    raw.splitToSequence(',').filterTo(linkedSetOf()) { it.isNotBlank() }

/** Map starting-point modes the map screen understands. */
private val VALID_MAP_STARTING_POINTS = setOf("OWN_PIN", "RESTORE_LAST", "FIT_ALL", "FIXED_LOCATION")

/**
 * Known, distinct nav tab ids with Map pinned first, or the default layout when fewer than two
 * usable tabs remain. Shared by stored settings, restored backups and the nav customizer.
 */
internal fun normalizedNavTabIds(raw: List<String>): List<String> {
    val known = ALL_NAV_SCREENS.mapTo(HashSet()) { it.route }
    val distinct = raw.map { it.trim() }.filter { it in known }.distinct()
    if (distinct.size < 2) return DEFAULT_NAV_TAB_IDS
    return listOf("map") + distinct.filterNot { it == "map" }
}

/** A start route on an active tab, or Map when it is not (or is unknown). */
internal fun normalizeStartRoute(route: String, navTabIds: List<String>): String =
    route.takeIf { it in navTabIds } ?: "map"

/** A map starting-point mode this build understands, or the default OWN_PIN. */
internal fun normalizeMapStartingPoint(mode: String): String =
    mode.takeIf { it in VALID_MAP_STARTING_POINTS } ?: "OWN_PIN"

/**
 * Regions that display road speed in mph. Used to pick a sensible default speed unit before
 * the user has explicitly chosen one. Android exposes no system-wide unit preference, so this
 * is a best-effort guess from the device locale that the user can override in Settings.
 */
private val IMPERIAL_SPEED_REGIONS = setOf(
    "US", "GB", "MM", "LR", "AG", "BS", "BZ", "DM", "GD", "GU",
    "KN", "LC", "MH", "FM", "MP", "PW", "PR", "VC", "VG", "VI", "WS"
)

private fun localeDefaultImperial(): Boolean =
    java.util.Locale.getDefault().country.uppercase(java.util.Locale.ROOT) in IMPERIAL_SPEED_REGIONS

data class AppSettings(
    val displayName: String = "",
    val heartbeatEnabled: Boolean = true,
    val stationaryIntervalMinutes: Int = 15,
    val walkingIntervalMinutes: Int = 5,
    val runningIntervalMinutes: Int = 2,
    val cyclingIntervalMinutes: Int = 3,
    val drivingIntervalMinutes: Int = 1,
    val lowBatteryIntervalMinutes: Int = 30,
    val onboardingComplete: Boolean = false,
    /** Empty list = always on. Active when any rule matches the current time. */
    val globalScheduleRules: List<ScheduleRule> = emptyList(),
    /** How long to keep received location data on this device (0 = forever). */
    val localLocationRetentionDays: Int = 90,
    /** How long to keep messages on this device (0 = forever). */
    val localMessageRetentionDays: Int = 90,
    /**
     * Hide history points closer than this to the previously shown one (metres).
     * Display-time filter only - every ping is still stored. 0 = show all.
     */
    val historyMinDistanceMeters: Int = 0,
    /**
     * Hide history points whose accuracy radius is larger than this (metres).
     * Display-time filter only - every ping is still stored, so lowering the
     * threshold re-reveals them. SOS pings are always shown. 0 = show all.
     */
    val historyMaxAccuracyMeters: Int = 0,
    /**
     * Don't broadcast or record own fixes whose accuracy radius is larger than
     * this (metres). A sender-side quality gate applied before storage and
     * transmission. SOS is never gated. 0 = broadcast every fix.
     */
    val sendMaxAccuracyMeters: Int = 0,
    val supervisedModeEnabled: Boolean = false,
    val supervisorPubkey: String = "",
    /** Supervised mode was requested but the supervisor hasn't accepted yet. */
    val supervisionPending: Boolean = false,
    /** When the current supervision request was sent (epoch seconds), 0 if none. */
    val supervisionRequestedAt: Long = 0,
    /** The request for [supervisionRequestedAt] was handed to the relay client (retry guard). */
    val supervisionRequestSent: Boolean = false,
    /** Ordered list of bottom-nav tab IDs the user has chosen to show. */
    val navTabIds: List<String> = DEFAULT_NAV_TAB_IDS,
    /** Route shown when the app first opens. Must be one of the active navTabIds. */
    val startRoute: String = "map",
    /** Hex colour string for the user's own map pin (e.g. "#1565C0"). Empty = auto from name. */
    val pinColor: String = "",
    /** The emoji on the user's own pin, as contacts see it. Empty = the initial of their name. */
    val pinEmoji: String = "",
    /** Persisted SOS state so it survives process death while HeartbeatService is sticky. */
    val sosActive: Boolean = false,
    /** Default zoom level (3-18) applied for all starting-point modes except Remember last position. */
    val mapStartZoom: Double = 16.0,
    /**
     * How the map centres on open.
     * "OWN_PIN" (default), "RESTORE_LAST", "FIT_ALL", "FIXED_LOCATION".
     */
    val mapStartingPoint: String = "OWN_PIN",
    val mapFixedLat: Double = 0.0,
    val mapFixedLng: Double = 0.0,
    /** Show speeds in mph instead of km/h. Defaults from the device locale. */
    val useImperialSpeed: Boolean = false,
    /** Use a 24-hour clock for displayed times. Defaults from the device's clock setting. */
    val use24HourTime: Boolean = true,
    /** Show elevation in feet instead of metres. Defaults from the device locale. */
    val useImperialElevation: Boolean = false,
    /** Show distances (accuracy, radii) in feet/miles instead of metres/km. Defaults from locale. */
    val useImperialDistance: Boolean = false,
    /** Notify this user when someone else gets an alert (proximity/geofence) about them. */
    val notifyOnTrackingAlerts: Boolean = false,
    /** Alert when a contact starts watching this device live (selects our pin). */
    val notifyWhenWatched: Boolean = false,
    /** Let the main map turn and tilt. Off keeps it flat with north at the top, and no compass or 2D/3D button. */
    val mapRotationEnabled: Boolean = true,
    /** The main map's light or dark style, once chosen with its button; null follows the phone. */
    val mapDark: Boolean? = null,
    /** The main map was last left in its 3D view. */
    val mapTilted: Boolean = false,
    /** Draw geofence circles on the map. Off by default so the map stays uncluttered. */
    val showGeofencesOnMap: Boolean = false,
    /**
     * Look up street addresses for history points, and search by address in the geofence
     * editor, via the device geocoder. Off by default: the platform Geocoder sends the
     * queried coordinates or typed address to the OS geocoding backend (Google on most
     * devices), which is at odds with the app's relay-only design, so it must be an
     * explicit, informed opt-in.
     */
    val reverseGeocodingEnabled: Boolean = false,
    /**
     * Required at next app-start (and after [appLockTimeoutSeconds] of background time)
     * biometric / device-credential prompt before the app contents are revealed.
     * [appLockTimeoutSeconds] == 0 means relock immediately on background; the value
     * choice is exposed as Immediate / 30s / 1m / 5m in Settings.
     */
    val appLockEnabled: Boolean = false,
    /** 0 = immediate on backgrounding. Positive seconds = grace period before relock. */
    val appLockTimeoutSeconds: Int = 0,
    /** App appearance: "SYSTEM" (follow OS), "LIGHT", "DARK". */
    val themeMode: String = "SYSTEM",
    /** Use Material You / dynamic color on Android 12+. Independent of [themeMode]. */
    val useDynamicColor: Boolean = true,
    /**
     * Colour of the user's own chat bubbles: "DEFAULT" follows the theme, otherwise a
     * [com.locapeer.ui.theme.BubbleColor] id (BLUE, GREEN, PURPLE, ORANGE, PINK).
     */
    val bubbleColor: String = "DEFAULT",
    /**
     * Set of relay URLs (built-in or custom) that the user has explicitly disabled.
     * If a URL is not in this set, it is considered enabled.
     */
    val disabledRelayUrls: Set<String> = emptySet(),
    /**
     * Extra relay URLs (wss://) the user added. Combined with the hardcoded
     * [HARDCODED_RELAYS] and peers' invite relays to form the live connection set.
     */
    val customRelays: List<String> = emptyList(),
    /**
     * If true, speed up own broadcasts while a contact has our pin selected (live view).
     */
    val allowLiveBoost: Boolean = true,
    /** Seconds between broadcasts while a contact is watching live (one of
     *  [com.locapeer.beacon.LIVE_UPDATE_INTERVAL_OPTIONS_S]). */
    val liveUpdateIntervalSeconds: Int = 5,
    /** Tell senders when their messages were read. */
    val readReceiptsEnabled: Boolean = true,
    /** Tell a contact while the user is typing to them. */
    val typingIndicatorEnabled: Boolean = true,
    /** Show a system notification for incoming chat / circle messages. */
    val messageNotificationsEnabled: Boolean = true,
    /** Show geofence / proximity / missed-location alerts. SOS alerts are always shown. */
    val alertNotificationsEnabled: Boolean = true,
    /** Suppress message and tracking-alert notifications during [quietStartMinute]..[quietEndMinute]. */
    val quietHoursEnabled: Boolean = false,
    /** Minutes of day the quiet window starts (inclusive), e.g. 1320 = 22:00. */
    val quietStartMinute: Int = 22 * 60,
    /** Minutes of day the quiet window ends (exclusive), e.g. 480 = 08:00. */
    val quietEndMinute: Int = 8 * 60,
    /** The stored settings can't be read right now, so all of these are only defaults. */
    val unreadable: Boolean = false
) {
    /**
     * True once the supervisor has accepted this device. Until then supervision is only
     * requested: the supervisor's app ignores unlock requests from a device it hasn't
     * accepted, so gating settings while pending could lock them for good. Also true while the
     * settings can't be read: whether the device is supervised isn't known then, and an unread
     * file must not lift the supervisor's locks.
     */
    val supervisionActive: Boolean get() = unreadable || (supervisedModeEnabled && !supervisionPending)

    /** Routine location sharing requires the stored enable switch and schedules to be available. */
    val canShareRoutineLocation: Boolean get() = !unreadable && heartbeatEnabled

    /**
     * Whether something must wait for the app to be unlocked. Also true while the settings can't be
     * read, as the app itself stays locked then (see [AppLockManager]).
     */
    val needsAppUnlock: Boolean get() = unreadable || appLockEnabled
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Reads the stored settings, with the default for each one never set. */
internal fun Preferences.toAppSettings(is24HourSystem: () -> Boolean): AppSettings {
    val navTabIds = normalizedNavTabIds(
        this[KEY_NAV_TAB_IDS]?.split(",").orEmpty()
    )
    return AppSettings(
        displayName = this[KEY_DISPLAY_NAME] ?: "",
        heartbeatEnabled = this[KEY_HEARTBEAT_ENABLED] ?: true,
        stationaryIntervalMinutes = this[KEY_STATIONARY_INTERVAL] ?: 15,
        walkingIntervalMinutes = this[KEY_WALKING_INTERVAL] ?: 5,
        runningIntervalMinutes = this[KEY_RUNNING_INTERVAL] ?: 2,
        cyclingIntervalMinutes = this[KEY_CYCLING_INTERVAL] ?: 3,
        drivingIntervalMinutes = this[KEY_DRIVING_INTERVAL] ?: 1,
        lowBatteryIntervalMinutes = this[KEY_LOW_BATTERY_INTERVAL] ?: 30,
        onboardingComplete = this[KEY_ONBOARDING_COMPLETE] ?: false,
        globalScheduleRules = this[KEY_GLOBAL_SCHEDULE_RULES]?.toSharingRules() ?: emptyList(),
        supervisedModeEnabled = this[KEY_SUPERVISED_MODE] ?: false,
        supervisorPubkey = this[KEY_SUPERVISOR_PUBKEY] ?: "",
        supervisionPending = this[KEY_SUPERVISION_PENDING] ?: false,
        supervisionRequestedAt = this[KEY_SUPERVISION_REQUESTED_AT] ?: 0L,
        supervisionRequestSent = this[KEY_SUPERVISION_REQUEST_SENT] ?: false,
        navTabIds = navTabIds,
        startRoute = normalizeStartRoute(this[KEY_START_ROUTE] ?: "map", navTabIds),
        localLocationRetentionDays = this[KEY_LOCAL_LOCATION_RETENTION] ?: 90,
        localMessageRetentionDays = this[KEY_LOCAL_MESSAGE_RETENTION] ?: 90,
        historyMinDistanceMeters = this[KEY_HISTORY_MIN_DISTANCE] ?: 0,
        historyMaxAccuracyMeters = this[KEY_HISTORY_MAX_ACCURACY] ?: 0,
        sendMaxAccuracyMeters = this[KEY_SEND_MAX_ACCURACY] ?: 0,
        // A restored or hand-edited colour must never reach toColorInt() unvalidated.
        pinColor = normalizeHexColor(this[KEY_PIN_COLOR] ?: ""),
        pinEmoji = normalizeEmoji(this[KEY_PIN_EMOJI] ?: ""),
        sosActive = this[KEY_SOS_ACTIVE] ?: false,
        mapStartZoom = this[KEY_MAP_START_ZOOM] ?: 16.0,
        mapStartingPoint = normalizeMapStartingPoint(this[KEY_MAP_STARTING_POINT] ?: "OWN_PIN"),
        mapFixedLat = this[KEY_MAP_FIXED_LAT] ?: 0.0,
        mapFixedLng = this[KEY_MAP_FIXED_LNG] ?: 0.0,
        useImperialSpeed = this[KEY_USE_IMPERIAL_SPEED] ?: localeDefaultImperial(),
        use24HourTime = this[KEY_USE_24_HOUR_TIME]
            ?: is24HourSystem(),
        useImperialElevation = this[KEY_USE_IMPERIAL_ELEVATION] ?: localeDefaultImperial(),
        useImperialDistance = this[KEY_USE_IMPERIAL_DISTANCE] ?: localeDefaultImperial(),
        notifyOnTrackingAlerts = this[KEY_NOTIFY_ON_TRACKING_ALERTS] ?: false,
        notifyWhenWatched = this[KEY_NOTIFY_WHEN_WATCHED] ?: false,
        mapRotationEnabled = this[KEY_MAP_ROTATION_ENABLED] ?: true,
        mapDark = this[KEY_MAP_DARK],
        mapTilted = this[KEY_MAP_TILTED] ?: false,
        showGeofencesOnMap = this[KEY_SHOW_GEOFENCES_ON_MAP] ?: false,
        reverseGeocodingEnabled = this[KEY_REVERSE_GEOCODING] ?: false,
        appLockEnabled = this[KEY_APP_LOCK_ENABLED] ?: false,
        appLockTimeoutSeconds = this[KEY_APP_LOCK_TIMEOUT_SECONDS] ?: 0,
        themeMode = this[KEY_THEME_MODE] ?: "SYSTEM",
        useDynamicColor = this[KEY_USE_DYNAMIC_COLOR] ?: true,
        bubbleColor = this[KEY_BUBBLE_COLOR] ?: "DEFAULT",
        disabledRelayUrls = this[KEY_DISABLED_RELAY_URLS]?.let(::parsePreferenceSet).orEmpty(),
        customRelays = this[KEY_CUSTOM_RELAYS]
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?: emptyList(),
        allowLiveBoost = this[KEY_ALLOW_LIVE_BOOST] ?: true,
        liveUpdateIntervalSeconds = com.locapeer.beacon.normalizeLiveUpdateIntervalSeconds(
            this[KEY_LIVE_UPDATE_INTERVAL_SECONDS]
        ),
        readReceiptsEnabled = this[KEY_READ_RECEIPTS] ?: true,
        typingIndicatorEnabled = this[KEY_TYPING_INDICATOR] ?: true,
        messageNotificationsEnabled = this[KEY_MESSAGE_NOTIFICATIONS] ?: true,
        alertNotificationsEnabled = this[KEY_ALERT_NOTIFICATIONS] ?: true,
        quietHoursEnabled = this[KEY_QUIET_HOURS_ENABLED] ?: false,
        quietStartMinute = this[KEY_QUIET_HOURS_START_MINUTE] ?: 22 * 60,
        quietEndMinute = this[KEY_QUIET_HOURS_END_MINUTE] ?: 8 * 60
    )
}

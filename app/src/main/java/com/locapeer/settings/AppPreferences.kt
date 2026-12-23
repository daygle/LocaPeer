package com.locapeer.settings

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.toSharingRules
import com.locapeer.ui.ALL_NAV_SCREENS
import com.locapeer.ui.DEFAULT_NAV_TAB_IDS
import com.locapeer.util.backgroundScope
import com.locapeer.util.normalizeHexColor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.settingsStore by preferencesDataStore(name = "locapeer_settings")
private const val TAG = "AppPreferences"
private val KEY_SUPERVISED_MODE = booleanPreferencesKey("supervised_mode")
private val KEY_SUPERVISOR_PUBKEY = stringPreferencesKey("supervisor_pubkey")
private val KEY_SUPERVISION_PENDING = booleanPreferencesKey("supervision_pending")
private val KEY_SUPERVISION_REQUESTED_AT = longPreferencesKey("supervision_requested_at")
private val KEY_SUPERVISION_RELEASE_APPROVED = booleanPreferencesKey("supervision_release_approved")
private val KEY_SUPERVISION_REQUEST_SENT = booleanPreferencesKey("supervision_request_sent")
private val KEY_WITHDRAWN_SUPERVISION_REQUESTS =
    stringPreferencesKey("withdrawn_supervision_requests")
private val KEY_PAUSES_NOT_RESPECTED = stringPreferencesKey("planned_pauses_not_respected")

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

/** Must be called inside a DataStore edit so competing answers cannot both succeed. */
internal fun applySupervisionRegistrationResponse(
    prefs: MutablePreferences, supervisorPubkey: String, requestedAt: Long, accepted: Boolean
): Boolean {
    if (prefs[KEY_SUPERVISED_MODE] != true || prefs[KEY_SUPERVISION_PENDING] != true ||
        prefs[KEY_SUPERVISOR_PUBKEY] != supervisorPubkey ||
        (prefs[KEY_SUPERVISION_REQUESTED_AT] ?: 0L) != requestedAt
    ) return false
    prefs[KEY_SUPERVISION_PENDING] = false
    prefs[KEY_SUPERVISION_REQUEST_SENT] = false
    if (!accepted) {
        prefs[KEY_SUPERVISED_MODE] = false
        prefs[KEY_SUPERVISOR_PUBKEY] = ""
    }
    return true
}

/**
 * A supervision registration this device withdrew before the supervisor answered it. A late
 * accept is declined only when it matches one of these, so a contact cannot make this device
 * publish a decline by sending an accept nobody asked for.
 */
@Serializable
data class WithdrawnSupervisionRequest(
    val supervisorPubkey: String,
    val requestedAt: Long,
    val withdrawnAtMs: Long
)

/** How long a withdrawn registration can still be matched by a late accept. */
internal const val WITHDRAWN_REQUEST_MAX_AGE_MS = 24 * 60 * 60_000L

/** Bound on stored withdrawn registrations; far more than one device can withdraw in a day. */
internal const val MAX_WITHDRAWN_REQUESTS = 8

/** The entries of [requests] that do not name [supervisorPubkey]. */
internal fun forgottenWithdrawnRequests(
    requests: List<WithdrawnSupervisionRequest>,
    supervisorPubkey: String
): List<WithdrawnSupervisionRequest> =
    requests.filterNot { it.supervisorPubkey.equals(supervisorPubkey, ignoreCase = true) }

/**
 * The registration [supervisorPubkey]'s accept answers, or null when it answers none this device
 * withdrew. Both the supervisor and the request time must match. A legacy accept without the
 * request time cannot identify which withdrawal it answers.
 */
internal fun List<WithdrawnSupervisionRequest>.matchingWithdrawnRequest(
    supervisorPubkey: String, requestedAt: Long?, nowMs: Long
): WithdrawnSupervisionRequest? = lastOrNull { entry ->
    nowMs - entry.withdrawnAtMs <= WITHDRAWN_REQUEST_MAX_AGE_MS &&
        entry.supervisorPubkey.equals(supervisorPubkey, ignoreCase = true) &&
        entry.requestedAt == requestedAt
}

/** A circle the user explicitly left: its owner at that moment, and when we left (epoch seconds). */
data class LeftCircle(
    val circleId: String,
    val creatorPubkey: String,
    val leftAt: Long,
    val controlVersion: Long? = null
)

/**
 * Upper bound on stored leave records. The record's only job is to stop a straggling
 * message re-creating a circle the user left; that matters for recent leaves, not for
 * hundreds of them, and the encoded list is read on every settings emission. 200 is far
 * more than a person accumulates and still bounds the string to a few tens of kilobytes.
 */
internal const val MAX_LEFT_CIRCLE_RECORDS = 200
// Matches EventIdDedupCache's default global cap.
internal const val MAX_PERSISTED_EVENT_IDS = 2000

/**
 * Decode the stored leave records: comma-separated `id:creator:leftAt` entries. A bare id written
 * by an older version decodes with no known owner and time 0.
 */
internal fun decodeLeftCircles(raw: String?): Map<String, LeftCircle> {
    if (raw.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, LeftCircle>()
    for (entry in raw.split(',')) {
        if (result.size >= MAX_LEFT_CIRCLE_RECORDS) break
        if (entry.isBlank()) continue
        val parts = entry.split(':')
        val leftAt = parts.getOrNull(2)?.toLongOrNull()
        if (parts.size in 3..4 && leftAt != null && parts[0].isNotBlank()) {
            result[parts[0]] = LeftCircle(parts[0], parts[1], leftAt, parts.getOrNull(3)?.toLongOrNull())
        } else {
            result[entry] = LeftCircle(entry, "", 0L)
        }
    }
    return result
}

/** Oldest leaves fall off first; a duplicate id keeps its most recent leave. */
internal fun encodeLeftCircles(circles: Collection<LeftCircle>): String =
    circles.asSequence()
        .sortedByDescending { it.leftAt }
        .distinctBy { it.circleId }
        .take(MAX_LEFT_CIRCLE_RECORDS)
        .joinToString(",") {
            val record = "${it.circleId}:${it.creatorPubkey}:${it.leftAt}"
            if (it.controlVersion == null) record else "$record:${it.controlVersion}"
        }

val HARDCODED_RELAYS = listOf(
    "wss://relay.daygle.net",
    "wss://nos.lol",
    "wss://relay.damus.io",
    "wss://relay.snort.social",
)

/**
 * The app's own relay, always used regardless of the public-relay toggle - it is the one
 * relay we control and the safe default rendezvous. The remaining [HARDCODED_RELAYS] are
 * large public Nostr relays: encrypted payloads are safe on them, but the event envelope
 * (recipient `p` tags, kinds, timing) is not, so a privacy-conscious user can switch them
 * off and rely on the primary plus their own custom
 * relays. Peers' invite supplied relays are always honoured so contacts can still connect.
 */
val PRIMARY_RELAY: String = HARDCODED_RELAYS.first()
val PUBLIC_RELAYS: List<String> = HARDCODED_RELAYS.drop(1)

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
    val drivingIntervalMinutes: Int = 2,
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
    val quietEndMinute: Int = 8 * 60
) {
    /**
     * True once the supervisor has accepted this device. Until then supervision is only
     * requested: the supervisor's app ignores unlock requests from a device it hasn't
     * accepted, so gating settings while pending could lock them for good.
     */
    val supervisionActive: Boolean get() = supervisedModeEnabled && !supervisionPending
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

@Singleton
class AppPreferences @Inject constructor(
    @ApplicationContext private val context: Context
) {
    // Deserializing AppSettings (30+ fields, plus CSV/JSON parsing) is done once here on a
    // background dispatcher and shared, instead of re-running for every collector on its own
    // (often main) thread. At app start a dozen+ collectors - Compose, several ViewModels,
    // the Application - subscribe to `settings`; sharing keeps that off the main thread and
    // collapses the redundant work into a single upstream, cutting cold-start jank.
    private val scope = backgroundScope("AppPreferences", Dispatchers.Default)

    private val KEY_DISPLAY_NAME = stringPreferencesKey("display_name")
    private val KEY_HEARTBEAT_ENABLED = booleanPreferencesKey("heartbeat_enabled")
    private val KEY_STATIONARY_INTERVAL = intPreferencesKey("stationary_interval")
    private val KEY_WALKING_INTERVAL = intPreferencesKey("walking_interval")
    private val KEY_RUNNING_INTERVAL = intPreferencesKey("running_interval")
    private val KEY_CYCLING_INTERVAL = intPreferencesKey("cycling_interval")
    private val KEY_DRIVING_INTERVAL = intPreferencesKey("driving_interval")
    private val KEY_LOW_BATTERY_INTERVAL = intPreferencesKey("low_battery_interval")
    private val KEY_ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
    private val KEY_GLOBAL_SCHEDULE_RULES = stringPreferencesKey("global_schedule_rules")
    private val KEY_NAV_TAB_IDS = stringPreferencesKey("nav_tab_ids")
    private val KEY_START_ROUTE = stringPreferencesKey("start_route")
    private val KEY_LOCAL_LOCATION_RETENTION = intPreferencesKey("local_location_retention_days")
    private val KEY_LOCAL_MESSAGE_RETENTION = intPreferencesKey("local_message_retention_days")
    private val KEY_HISTORY_MIN_DISTANCE = intPreferencesKey("history_min_distance_m")
    private val KEY_HISTORY_MAX_ACCURACY = intPreferencesKey("history_max_accuracy_m")
    private val KEY_SEND_MAX_ACCURACY = intPreferencesKey("send_max_accuracy_m")
    private val KEY_PIN_COLOR = stringPreferencesKey("pin_color")
    private val KEY_SOS_ACTIVE = booleanPreferencesKey("sos_active")
    private val KEY_LAST_CONTROL_SUB_EPOCH = longPreferencesKey("last_control_sub_epoch")
    private val KEY_LAST_HEARTBEAT_SUB_EPOCH = longPreferencesKey("last_heartbeat_sub_epoch")
    private val KEY_LAST_MESSAGE_SUB_EPOCH = longPreferencesKey("last_message_sub_epoch")
    private val KEY_MAP_START_ZOOM = doublePreferencesKey("map_start_zoom")
    private val KEY_MAP_STARTING_POINT = stringPreferencesKey("map_starting_point")
    private val KEY_MAP_FIXED_LAT = doublePreferencesKey("map_fixed_lat")
    private val KEY_MAP_FIXED_LNG = doublePreferencesKey("map_fixed_lng")
    private val KEY_RECENT_EVENT_IDS = stringPreferencesKey("recent_event_ids")
    private val KEY_LEFT_CIRCLE_IDS = stringPreferencesKey("left_circle_ids")
    private val KEY_PENDING_CIRCLE_DISBANDS = stringPreferencesKey("pending_circle_disbands")
    private val KEY_USE_IMPERIAL_SPEED = booleanPreferencesKey("use_imperial_speed")
    private val KEY_USE_24_HOUR_TIME = booleanPreferencesKey("use_24_hour_time")
    private val KEY_USE_IMPERIAL_ELEVATION = booleanPreferencesKey("use_imperial_elevation")
    private val KEY_USE_IMPERIAL_DISTANCE = booleanPreferencesKey("use_imperial_distance")
    private val KEY_NOTIFY_ON_TRACKING_ALERTS = booleanPreferencesKey("notify_on_tracking_alerts")
    private val KEY_NOTIFY_WHEN_WATCHED = booleanPreferencesKey("notify_when_watched")
    private val KEY_SHOW_GEOFENCES_ON_MAP = booleanPreferencesKey("show_geofences_on_map")
    private val KEY_REVERSE_GEOCODING = booleanPreferencesKey("reverse_geocoding_enabled")
    private val KEY_APP_LOCK_ENABLED = booleanPreferencesKey("app_lock_enabled")
    private val KEY_APP_LOCK_TIMEOUT_SECONDS = intPreferencesKey("app_lock_timeout_seconds")
    private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
    private val KEY_USE_DYNAMIC_COLOR = booleanPreferencesKey("use_dynamic_color")
    private val KEY_BUBBLE_COLOR = stringPreferencesKey("bubble_color")
    private val KEY_DISABLED_RELAY_URLS = stringPreferencesKey("disabled_relay_urls")
    private val KEY_CUSTOM_RELAYS = stringPreferencesKey("custom_relays")
    private val KEY_ALLOW_LIVE_BOOST = booleanPreferencesKey("allow_live_boost")
    private val KEY_LIVE_UPDATE_INTERVAL_SECONDS = intPreferencesKey("live_update_interval_seconds")
    private val KEY_READ_RECEIPTS = booleanPreferencesKey("read_receipts_enabled")
    private val KEY_TYPING_INDICATOR = booleanPreferencesKey("typing_indicator_enabled")
    private val KEY_MESSAGE_NOTIFICATIONS = booleanPreferencesKey("message_notifications_enabled")
    private val KEY_ALERT_NOTIFICATIONS = booleanPreferencesKey("alert_notifications_enabled")
    private val KEY_QUIET_HOURS_ENABLED = booleanPreferencesKey("quiet_hours_enabled")
    private val KEY_QUIET_HOURS_START_MINUTE = intPreferencesKey("quiet_hours_start_minute")
    private val KEY_QUIET_HOURS_END_MINUTE = intPreferencesKey("quiet_hours_end_minute")
    private val KEY_MUTED_CONVERSATIONS = stringPreferencesKey("muted_conversations")
    private val KEY_SUPERVISION_STARTED_AT = stringPreferencesKey("supervision_started_at")
    private val KEY_SUPERVISION_INVITES_AWAITING = stringPreferencesKey("supervision_invites_awaiting")

    // The lock gate must distinguish an unreadable DataStore from a disabled lock.
    internal val lockSettings: Flow<Pair<Boolean, Int>> = context.settingsStore.data.map {
        (it[KEY_APP_LOCK_ENABLED] ?: false) to (it[KEY_APP_LOCK_TIMEOUT_SECONDS] ?: 0)
    }

    val settings: Flow<AppSettings> = context.settingsStore.data
        .catch { exception ->
            if (exception is IOException) {
                Log.e(TAG, "Error reading settings DataStore", exception)
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            val navTabIds = normalizedNavTabIds(
                prefs[KEY_NAV_TAB_IDS]?.split(",").orEmpty()
            )
            AppSettings(
                displayName = prefs[KEY_DISPLAY_NAME] ?: "",
                heartbeatEnabled = prefs[KEY_HEARTBEAT_ENABLED] ?: true,
                stationaryIntervalMinutes = prefs[KEY_STATIONARY_INTERVAL] ?: 15,
                walkingIntervalMinutes = prefs[KEY_WALKING_INTERVAL] ?: 5,
                runningIntervalMinutes = prefs[KEY_RUNNING_INTERVAL] ?: 2,
                cyclingIntervalMinutes = prefs[KEY_CYCLING_INTERVAL] ?: 3,
                drivingIntervalMinutes = prefs[KEY_DRIVING_INTERVAL] ?: 2,
                lowBatteryIntervalMinutes = prefs[KEY_LOW_BATTERY_INTERVAL] ?: 30,
                onboardingComplete = prefs[KEY_ONBOARDING_COMPLETE] ?: false,
                globalScheduleRules = prefs[KEY_GLOBAL_SCHEDULE_RULES]?.toSharingRules() ?: emptyList(),
                supervisedModeEnabled = prefs[KEY_SUPERVISED_MODE] ?: false,
                supervisorPubkey = prefs[KEY_SUPERVISOR_PUBKEY] ?: "",
                supervisionPending = prefs[KEY_SUPERVISION_PENDING] ?: false,
                supervisionRequestedAt = prefs[KEY_SUPERVISION_REQUESTED_AT] ?: 0L,
                supervisionRequestSent = prefs[KEY_SUPERVISION_REQUEST_SENT] ?: false,
                navTabIds = navTabIds,
                startRoute = normalizeStartRoute(prefs[KEY_START_ROUTE] ?: "map", navTabIds),
                localLocationRetentionDays = prefs[KEY_LOCAL_LOCATION_RETENTION] ?: 90,
                localMessageRetentionDays = prefs[KEY_LOCAL_MESSAGE_RETENTION] ?: 90,
                historyMinDistanceMeters = prefs[KEY_HISTORY_MIN_DISTANCE] ?: 0,
                historyMaxAccuracyMeters = prefs[KEY_HISTORY_MAX_ACCURACY] ?: 0,
                sendMaxAccuracyMeters = prefs[KEY_SEND_MAX_ACCURACY] ?: 0,
                // A restored or hand-edited colour must never reach toColorInt() unvalidated.
                pinColor = normalizeHexColor(prefs[KEY_PIN_COLOR] ?: ""),
                sosActive = prefs[KEY_SOS_ACTIVE] ?: false,
                mapStartZoom = prefs[KEY_MAP_START_ZOOM] ?: 16.0,
                mapStartingPoint = normalizeMapStartingPoint(prefs[KEY_MAP_STARTING_POINT] ?: "OWN_PIN"),
                mapFixedLat = prefs[KEY_MAP_FIXED_LAT] ?: 0.0,
                mapFixedLng = prefs[KEY_MAP_FIXED_LNG] ?: 0.0,
                useImperialSpeed = prefs[KEY_USE_IMPERIAL_SPEED] ?: localeDefaultImperial(),
                use24HourTime = prefs[KEY_USE_24_HOUR_TIME]
                    ?: android.text.format.DateFormat.is24HourFormat(context),
                useImperialElevation = prefs[KEY_USE_IMPERIAL_ELEVATION] ?: localeDefaultImperial(),
                useImperialDistance = prefs[KEY_USE_IMPERIAL_DISTANCE] ?: localeDefaultImperial(),
                notifyOnTrackingAlerts = prefs[KEY_NOTIFY_ON_TRACKING_ALERTS] ?: false,
                notifyWhenWatched = prefs[KEY_NOTIFY_WHEN_WATCHED] ?: false,
                showGeofencesOnMap = prefs[KEY_SHOW_GEOFENCES_ON_MAP] ?: false,
                reverseGeocodingEnabled = prefs[KEY_REVERSE_GEOCODING] ?: false,
                appLockEnabled = prefs[KEY_APP_LOCK_ENABLED] ?: false,
                appLockTimeoutSeconds = prefs[KEY_APP_LOCK_TIMEOUT_SECONDS] ?: 0,
                themeMode = prefs[KEY_THEME_MODE] ?: "SYSTEM",
                useDynamicColor = prefs[KEY_USE_DYNAMIC_COLOR] ?: true,
                bubbleColor = prefs[KEY_BUBBLE_COLOR] ?: "DEFAULT",
                disabledRelayUrls = prefs[KEY_DISABLED_RELAY_URLS]?.let(::parsePreferenceSet).orEmpty(),
                customRelays = prefs[KEY_CUSTOM_RELAYS]
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?: emptyList(),
                allowLiveBoost = prefs[KEY_ALLOW_LIVE_BOOST] ?: true,
                liveUpdateIntervalSeconds = com.locapeer.beacon.normalizeLiveUpdateIntervalSeconds(
                    prefs[KEY_LIVE_UPDATE_INTERVAL_SECONDS]
                ),
                readReceiptsEnabled = prefs[KEY_READ_RECEIPTS] ?: true,
                typingIndicatorEnabled = prefs[KEY_TYPING_INDICATOR] ?: true,
                messageNotificationsEnabled = prefs[KEY_MESSAGE_NOTIFICATIONS] ?: true,
                alertNotificationsEnabled = prefs[KEY_ALERT_NOTIFICATIONS] ?: true,
                quietHoursEnabled = prefs[KEY_QUIET_HOURS_ENABLED] ?: false,
                quietStartMinute = prefs[KEY_QUIET_HOURS_START_MINUTE] ?: 22 * 60,
                quietEndMinute = prefs[KEY_QUIET_HOURS_END_MINUTE] ?: 8 * 60
            )
        }
        // The store also holds sync bookkeeping (dedup event ids, catch-up epochs) that is
        // rewritten constantly in the background; without this every such write re-emitted an
        // identical AppSettings to every collector (service reschedules, UI recompositions).
        .distinctUntilChanged()
        // replay = 1 caches the latest settings so newly-mounted screens get it immediately
        // (no spinner flash) without re-reading disk; WhileSubscribed lets the upstream stop
        // when nothing is observing. No synthetic initial value is emitted, so the existing
        // `null`-until-loaded semantics in MainActivity (onboarding spinner) are preserved.
        .shareIn(scope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    suspend fun updateDisplayName(name: String) {
        context.settingsStore.edit {
            if (it[KEY_DISPLAY_NAME] != name) it[KEY_DISPLAY_NAME] = name
        }
    }

    suspend fun setHeartbeatEnabled(enabled: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_HEARTBEAT_ENABLED] != enabled) it[KEY_HEARTBEAT_ENABLED] = enabled
        }
    }

    suspend fun setOnboardingComplete(complete: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_ONBOARDING_COMPLETE] != complete) it[KEY_ONBOARDING_COMPLETE] = complete
        }
    }

    suspend fun setSupervisedMode(enabled: Boolean, supervisorPubkey: String) {
        context.settingsStore.edit {
            // Record the registration being dropped before its fields are overwritten, so a
            // late accept from that supervisor can still be matched and declined.
            if (!enabled) recordWithdrawnRequest(it)
            it[KEY_SUPERVISED_MODE] = enabled
            it[KEY_SUPERVISOR_PUBKEY] = supervisorPubkey
            // A new request waits for the supervisor's acceptance before it gates anything.
            it[KEY_SUPERVISION_PENDING] = enabled
            it[KEY_SUPERVISION_REQUESTED_AT] = if (enabled) System.currentTimeMillis() / 1000 else 0L
            // Nothing has been published yet for this request; the send marks it.
            it[KEY_SUPERVISION_REQUEST_SENT] = false
        }
    }

    /** Apply a registration answer only if the same request is still pending. */
    suspend fun applySupervisionRegistrationResponse(
        supervisorPubkey: String, requestedAt: Long, accepted: Boolean
    ): Boolean {
        var applied = false
        context.settingsStore.edit {
            applied = applySupervisionRegistrationResponse(it, supervisorPubkey, requestedAt, accepted)
        }
        return applied
    }

    suspend fun setNavTabIds(ids: List<String>) {
        val normalized = normalizedNavTabIds(ids)
        context.settingsStore.edit {
            // Normalise the stored route against the previous tab list first: a route hidden by
            // an earlier removal must not come back when its tab is re-enabled.
            val previousNav = normalizedNavTabIds(it[KEY_NAV_TAB_IDS]?.split(",").orEmpty())
            val currentStart = normalizeStartRoute(it[KEY_START_ROUTE] ?: "map", previousNav)
            it[KEY_NAV_TAB_IDS] = normalized.joinToString(",")
            it[KEY_START_ROUTE] = normalizeStartRoute(currentStart, normalized)
        }
    }

    suspend fun setStartRoute(route: String) {
        context.settingsStore.edit {
            val navTabIds = normalizedNavTabIds(it[KEY_NAV_TAB_IDS]?.split(",").orEmpty())
            val normalized = normalizeStartRoute(route, navTabIds)
            if (it[KEY_START_ROUTE] != normalized) it[KEY_START_ROUTE] = normalized
        }
    }

    /**
     * Read just the heartbeat switch without falling back to defaults on an I/O error (the
     * default is ON). Lets the location service fail closed when settings cannot be read.
     */
    suspend fun heartbeatEnabledStrict(): Boolean =
        context.settingsStore.data.first()[KEY_HEARTBEAT_ENABLED] ?: true

    suspend fun setRelayEnabled(url: String, enabled: Boolean) {
        if (!enabled && !isStorableRelay(url)) return
        context.settingsStore.edit { prefs ->
            val current = parsePreferenceSet(prefs[KEY_DISABLED_RELAY_URLS].orEmpty())
            if (enabled) current.remove(url) else current.add(url)
            prefs[KEY_DISABLED_RELAY_URLS] = current.joinToString(",")
        }
    }

    /** Persist the user's custom relay list (already validated/deduped by the caller). */
    suspend fun setCustomRelays(urls: List<String>) {
        // Stored comma-separated: a URL containing a comma or whitespace (possible in a
        // restored backup) would split into bogus entries, so it is dropped here.
        val clean = cleanRelayUrls(urls)
        context.settingsStore.edit { it[KEY_CUSTOM_RELAYS] = clean.joinToString(",") }
    }

    /** Adds or removes one custom relay in a single edit, so two quick changes can't
     *  overwrite each other the way writing back a list read earlier could. */
    suspend fun updateCustomRelay(url: String, add: Boolean) {
        if (add && !isStorableRelay(url)) return
        context.settingsStore.edit { prefs ->
            val current = prefs[KEY_CUSTOM_RELAYS]?.split(",")?.filter { it.isNotBlank() }.orEmpty()
            val updated = if (add) (current + url).distinct() else current - url
            prefs[KEY_CUSTOM_RELAYS] = updated.joinToString(",")
            if (!add) {
                // A removed custom relay must not stay disabled: re-adding it later would
                // otherwise silently come back switched off.
                val disabled = parsePreferenceSet(prefs[KEY_DISABLED_RELAY_URLS].orEmpty())
                if (disabled.remove(url)) {
                    prefs[KEY_DISABLED_RELAY_URLS] = disabled.joinToString(",")
                }
            }
        }
    }

    /** Restore the complete set using the same storage rules as custom relays. */
    suspend fun setDisabledRelayUrls(urls: Set<String>) {
        context.settingsStore.edit { it[KEY_DISABLED_RELAY_URLS] = cleanRelayUrls(urls).joinToString(",") }
    }

    suspend fun setLocalLocationRetentionDays(days: Int) {
        context.settingsStore.edit { it[KEY_LOCAL_LOCATION_RETENTION] = days }
    }

    suspend fun setLocalMessageRetentionDays(days: Int) {
        context.settingsStore.edit { it[KEY_LOCAL_MESSAGE_RETENTION] = days }
    }

    suspend fun setHistoryMinDistanceMeters(meters: Int) {
        context.settingsStore.edit { it[KEY_HISTORY_MIN_DISTANCE] = meters }
    }

    suspend fun setHistoryMaxAccuracyMeters(meters: Int) {
        context.settingsStore.edit { it[KEY_HISTORY_MAX_ACCURACY] = meters }
    }

    suspend fun setSendMaxAccuracyMeters(meters: Int) {
        context.settingsStore.edit { it[KEY_SEND_MAX_ACCURACY] = meters }
    }

    suspend fun setPinColor(hex: String) {
        val normalized = normalizeHexColor(hex)
        context.settingsStore.edit {
            if (it[KEY_PIN_COLOR] != normalized) it[KEY_PIN_COLOR] = normalized
        }
    }

    suspend fun setSosActive(active: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_SOS_ACTIVE] != active) it[KEY_SOS_ACTIVE] = active
        }
    }

    suspend fun setMapStartZoom(zoom: Double) {
        context.settingsStore.edit {
            if (it[KEY_MAP_START_ZOOM] != zoom) it[KEY_MAP_START_ZOOM] = zoom
        }
    }

    suspend fun setMapStartingPoint(mode: String) {
        val normalized = normalizeMapStartingPoint(mode)
        context.settingsStore.edit {
            if (it[KEY_MAP_STARTING_POINT] != normalized) it[KEY_MAP_STARTING_POINT] = normalized
        }
    }

    /** Applies all three units of [system] in one write, so no half-applied mix is ever shown. */
    suspend fun setUnitSystem(system: UnitSystem) {
        context.settingsStore.edit {
            it[KEY_USE_IMPERIAL_SPEED] = system.imperialSpeed
            it[KEY_USE_IMPERIAL_DISTANCE] = system.imperialDistance
            it[KEY_USE_IMPERIAL_ELEVATION] = system.imperialElevation
        }
    }

    suspend fun setUseImperialSpeed(imperial: Boolean) {
        context.settingsStore.edit { it[KEY_USE_IMPERIAL_SPEED] = imperial }
    }

    suspend fun setUse24HourTime(use24Hour: Boolean) {
        context.settingsStore.edit { it[KEY_USE_24_HOUR_TIME] = use24Hour }
    }

    suspend fun setUseImperialElevation(imperial: Boolean) {
        context.settingsStore.edit { it[KEY_USE_IMPERIAL_ELEVATION] = imperial }
    }

    suspend fun setUseImperialDistance(imperial: Boolean) {
        context.settingsStore.edit { it[KEY_USE_IMPERIAL_DISTANCE] = imperial }
    }

    suspend fun setNotifyWhenWatched(notify: Boolean) {
        context.settingsStore.edit { it[KEY_NOTIFY_WHEN_WATCHED] = notify }
    }

    suspend fun setNotifyOnTrackingAlerts(notify: Boolean) {
        context.settingsStore.edit { it[KEY_NOTIFY_ON_TRACKING_ALERTS] = notify }
    }

    suspend fun setShowGeofencesOnMap(show: Boolean) {
        context.settingsStore.edit { it[KEY_SHOW_GEOFENCES_ON_MAP] = show }
    }

    suspend fun setReverseGeocodingEnabled(enabled: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_REVERSE_GEOCODING] != enabled) it[KEY_REVERSE_GEOCODING] = enabled
        }
    }

    suspend fun setAppLockEnabled(enabled: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_APP_LOCK_ENABLED] != enabled) it[KEY_APP_LOCK_ENABLED] = enabled
        }
    }

    suspend fun setAppLockTimeoutSeconds(seconds: Int) {
        context.settingsStore.edit {
            val s = seconds.coerceAtLeast(0)
            if (it[KEY_APP_LOCK_TIMEOUT_SECONDS] != s) it[KEY_APP_LOCK_TIMEOUT_SECONDS] = s
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.settingsStore.edit {
            if (it[KEY_THEME_MODE] != mode.name) it[KEY_THEME_MODE] = mode.name
        }
    }

    suspend fun setUseDynamicColor(use: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_USE_DYNAMIC_COLOR] != use) it[KEY_USE_DYNAMIC_COLOR] = use
        }
    }

    suspend fun setBubbleColor(id: String) {
        context.settingsStore.edit {
            if (it[KEY_BUBBLE_COLOR] != id) it[KEY_BUBBLE_COLOR] = id
        }
    }

    suspend fun setAllowLiveBoost(enabled: Boolean) {
        context.settingsStore.edit { it[KEY_ALLOW_LIVE_BOOST] = enabled }
    }

    suspend fun setLiveUpdateIntervalSeconds(seconds: Int) {
        val value = com.locapeer.beacon.normalizeLiveUpdateIntervalSeconds(seconds)
        context.settingsStore.edit { it[KEY_LIVE_UPDATE_INTERVAL_SECONDS] = value }
    }

    suspend fun setReadReceiptsEnabled(enabled: Boolean) {
        context.settingsStore.edit { if (it[KEY_READ_RECEIPTS] != enabled) it[KEY_READ_RECEIPTS] = enabled }
    }

    suspend fun setTypingIndicatorEnabled(enabled: Boolean) {
        context.settingsStore.edit { if (it[KEY_TYPING_INDICATOR] != enabled) it[KEY_TYPING_INDICATOR] = enabled }
    }

    suspend fun setMessageNotificationsEnabled(enabled: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_MESSAGE_NOTIFICATIONS] != enabled) it[KEY_MESSAGE_NOTIFICATIONS] = enabled
        }
    }

    suspend fun setAlertNotificationsEnabled(enabled: Boolean) {
        context.settingsStore.edit {
            if (it[KEY_ALERT_NOTIFICATIONS] != enabled) it[KEY_ALERT_NOTIFICATIONS] = enabled
        }
    }

    suspend fun setQuietHours(enabled: Boolean?, startMinute: Int = -1, endMinute: Int = -1) {
        context.settingsStore.edit { prefs ->
            if (enabled != null) prefs[KEY_QUIET_HOURS_ENABLED] = enabled
            if (startMinute >= 0) prefs[KEY_QUIET_HOURS_START_MINUTE] = startMinute
            if (endMinute >= 0) prefs[KEY_QUIET_HOURS_END_MINUTE] = endMinute
        }
    }

    /** Sets both ends of the quiet-hours window in one edit, so readers never see a
     *  half-updated window (new start with the old end). */
    suspend fun setQuietWindow(startMinute: Int, endMinute: Int) {
        context.settingsStore.edit {
            it[KEY_QUIET_HOURS_START_MINUTE] = startMinute.coerceIn(0, 1439)
            it[KEY_QUIET_HOURS_END_MINUTE] = endMinute.coerceIn(0, 1439)
        }
    }

    suspend fun setMapFixedLocation(lat: Double, lng: Double) {
        context.settingsStore.edit {
            it[KEY_MAP_FIXED_LAT] = lat
            it[KEY_MAP_FIXED_LNG] = lng
        }
    }

    /** Returns the epoch second of the last successful control-event catch-up subscription start. */
    suspend fun getLastControlSubEpoch(): Long =
        context.settingsStore.data.first()[KEY_LAST_CONTROL_SUB_EPOCH] ?: 0L

    suspend fun setLastControlSubEpoch(epoch: Long) {
        context.settingsStore.edit { it[KEY_LAST_CONTROL_SUB_EPOCH] = epoch }
    }

    /** Returns the epoch second up to which peer heartbeats have been synced from relays. */
    suspend fun getLastHeartbeatSubEpoch(): Long =
        context.settingsStore.data.first()[KEY_LAST_HEARTBEAT_SUB_EPOCH] ?: 0L

    suspend fun setLastHeartbeatSubEpoch(epoch: Long) {
        context.settingsStore.edit { it[KEY_LAST_HEARTBEAT_SUB_EPOCH] = epoch }
    }

    /** Returns the epoch second up to which messages and receipts have been synced from
     *  relays, or 0 if they never have been. */
    suspend fun getLastMessageSubEpoch(): Long =
        context.settingsStore.data.first()[KEY_LAST_MESSAGE_SUB_EPOCH] ?: 0L

    suspend fun setLastMessageSubEpoch(epoch: Long) {
        context.settingsStore.edit { it[KEY_LAST_MESSAGE_SUB_EPOCH] = epoch }
    }

    /** Persisted contact-add intents for the supervised approval queue (JSON string; see
     *  ContactAddApprovalManager). Survives process death so a decision that lands right
     *  after a restart can still complete the queued add. */
    private val KEY_CONTACT_ADD_INTENTS = stringPreferencesKey("contact_add_intents")

    suspend fun getContactAddIntentsJson(): String? {
        val prefs = context.settingsStore.data.first()
        return prefs[KEY_CONTACT_ADD_INTENTS]
    }

    suspend fun setContactAddIntentsJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_CONTACT_ADD_INTENTS) else prefs[KEY_CONTACT_ADD_INTENTS] = json
        }
    }

    /** Register answers waiting for the relay (JSON string; see SupervisionResponseSender).
     *  Written before publishing so a failed or interrupted send is retried on next start. */
    private val KEY_PENDING_REGISTER_RESPONSES = stringPreferencesKey("pending_register_responses")

    suspend fun getPendingRegisterResponsesJson(): String? =
        context.settingsStore.data.first()[KEY_PENDING_REGISTER_RESPONSES]

    suspend fun setPendingRegisterResponsesJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_PENDING_REGISTER_RESPONSES)
            else prefs[KEY_PENDING_REGISTER_RESPONSES] = json
        }
    }

    /** Supervision invites (kind 1061) waiting for the relay (JSON string; see
     *  SupervisionInviteSender). Written before publishing so an unsent invitation survives a
     *  failed send instead of leaving the switch showing a supervision never proposed. */
    private val KEY_PENDING_SUPERVISION_INVITES = stringPreferencesKey("pending_supervision_invites")

    suspend fun getPendingSupervisionInvitesJson(): String? =
        context.settingsStore.data.first()[KEY_PENDING_SUPERVISION_INVITES]

    suspend fun setPendingSupervisionInvitesJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_PENDING_SUPERVISION_INVITES)
            else prefs[KEY_PENDING_SUPERVISION_INVITES] = json
        }
    }

    /** Track answers (accept or decline) a previous process had not sent yet (JSON string;
     *  see TrackResponseSender). Written before publishing so a failed reply survives a
     *  restart instead of leaving the requester without an answer. */
    private val KEY_PENDING_TRACK_RESPONSES = stringPreferencesKey("pending_track_responses")

    suspend fun getPendingTrackResponsesJson(): String? =
        context.settingsStore.data.first()[KEY_PENDING_TRACK_RESPONSES]

    suspend fun setPendingTrackResponsesJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_PENDING_TRACK_RESPONSES)
            else prefs[KEY_PENDING_TRACK_RESPONSES] = json
        }
    }

    /** Supervision-ended notices (kind 1063) waiting for the relay (JSON string; see
     *  SupervisionEndedSender). Written before publishing so an interrupted send is replayed
     *  at the next start or reconnect instead of orphaning the other device. */
    private val KEY_PENDING_SUPERVISION_END_NOTICES = stringPreferencesKey("pending_supervision_end_notices")

    suspend fun getPendingSupervisionEndNoticesJson(): String? =
        context.settingsStore.data.first()[KEY_PENDING_SUPERVISION_END_NOTICES]

    suspend fun setPendingSupervisionEndNoticesJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_PENDING_SUPERVISION_END_NOTICES)
            else prefs[KEY_PENDING_SUPERVISION_END_NOTICES] = json
        }
    }

    /**
     * Settings-change entries a supervised device still owes its supervisor (JSON string;
     * see SupervisionChangeReporter). Written the moment a change is recorded so a process
     * death inside the report's debounce window cannot drop it.
     */
    private val KEY_SUPERVISION_CHANGE_BUFFER = stringPreferencesKey("supervision_change_buffer")

    suspend fun getSupervisionChangeBufferJson(): String? =
        context.settingsStore.data.first()[KEY_SUPERVISION_CHANGE_BUFFER]

    suspend fun setSupervisionChangeBufferJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_SUPERVISION_CHANGE_BUFFER)
            else prefs[KEY_SUPERVISION_CHANGE_BUFFER] = json
        }
    }

    /**
     * Supervisor decisions recorded before their publish (JSON string; see
     * SupervisionApprovalManager). Written before sending so an outage or a process death
     * cannot lose the answer a supervised device is waiting for.
     */
    private val KEY_PENDING_SUPERVISION_ANSWERS = stringPreferencesKey("pending_supervision_answers")

    suspend fun getPendingSupervisionAnswersJson(): String? =
        context.settingsStore.data.first()[KEY_PENDING_SUPERVISION_ANSWERS]

    suspend fun setPendingSupervisionAnswersJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_PENDING_SUPERVISION_ANSWERS)
            else prefs[KEY_PENDING_SUPERVISION_ANSWERS] = json
        }
    }

    /**
     * Answers to supervision invites the user accepted or declined but which have not been
     * published yet (JSON string; see SupervisionInviteResponder). Written when the
     * notification action arrives so an outage or a process death cannot hide the decision
     * from the supervisor.
     */
    private val KEY_PENDING_SUPERVISION_INVITE_RESPONSES =
        stringPreferencesKey("pending_supervision_invite_responses")

    suspend fun getPendingSupervisionInviteResponsesJson(): String? =
        context.settingsStore.data.first()[KEY_PENDING_SUPERVISION_INVITE_RESPONSES]

    suspend fun setPendingSupervisionInviteResponsesJson(json: String?) {
        context.settingsStore.edit { prefs ->
            if (json == null) prefs.remove(KEY_PENDING_SUPERVISION_INVITE_RESPONSES)
            else prefs[KEY_PENDING_SUPERVISION_INVITE_RESPONSES] = json
        }
    }

    /**
     * Full settings wipe for "Delete identity & erase all data": every key in the settings
     * store (name, intervals, schedules, relays, mute lists, supervision, SOS flag, sync
     * bookmarks). Returns the store to pristine DataStore state; next launch generates a new
     * identity and starts onboarding.
     */
    suspend fun wipeAllSettings() {
        context.settingsStore.edit { it.clear() }
    }

    suspend fun clearSupervisedMode() {
        context.settingsStore.edit {
            recordWithdrawnRequest(it)
            clearSupervisionState(it)
        }
    }

    /** Ends supervision inside an edit, however it ended. */
    private fun clearSupervisionState(prefs: MutablePreferences) {
        prefs[KEY_SUPERVISED_MODE] = false
        prefs[KEY_SUPERVISOR_PUBKEY] = ""
        prefs[KEY_SUPERVISION_PENDING] = false
        prefs[KEY_SUPERVISION_REQUEST_SENT] = false
        // The release has been applied; never let a stale marker end a later supervision.
        prefs[KEY_SUPERVISION_RELEASE_APPROVED] = false
        // Change reports describe a supervision that no longer exists; a summary that
        // can never be sent would otherwise be retried at every start.
        prefs.remove(KEY_SUPERVISION_CHANGE_BUFFER)
        // Unsent supervision-invite answers are deliberately kept. They are only ever
        // declines owed to OTHER supervisors (accepting goes through a register request),
        // and SupervisionInviteResponder holds them in memory too, so wiping the stored
        // copy here would not stop them and could only lose one across a restart.
    }

    /**
     * Remember the registration being withdrawn, so a late accept that answers it can still be
     * declined. Called inside an edit, before the supervision fields are cleared.
     */
    private fun recordWithdrawnRequest(prefs: MutablePreferences) {
        val pubkey = prefs[KEY_SUPERVISOR_PUBKEY].orEmpty()
        val requestedAt = prefs[KEY_SUPERVISION_REQUESTED_AT] ?: 0L
        if (pubkey.isBlank() || requestedAt <= 0L) return
        val now = System.currentTimeMillis()
        val kept = decodeWithdrawnRequests(prefs[KEY_WITHDRAWN_SUPERVISION_REQUESTS])
            .filter { now - it.withdrawnAtMs <= WITHDRAWN_REQUEST_MAX_AGE_MS }
            .filterNot { it.supervisorPubkey.equals(pubkey, ignoreCase = true) && it.requestedAt == requestedAt }
            .takeLast(MAX_WITHDRAWN_REQUESTS - 1)
        prefs[KEY_WITHDRAWN_SUPERVISION_REQUESTS] =
            Json.encodeToString(kept + WithdrawnSupervisionRequest(pubkey, requestedAt, now))
    }

    private fun decodeWithdrawnRequests(raw: String?): List<WithdrawnSupervisionRequest> =
        raw?.let {
            runCatching { Json.decodeFromString<List<WithdrawnSupervisionRequest>>(it) }.getOrNull()
        }.orEmpty()

    /** The registration [supervisorPubkey]'s accept answers, or null when it answers none. */
    suspend fun matchingWithdrawnSupervisionRequest(
        supervisorPubkey: String, requestedAt: Long?
    ): WithdrawnSupervisionRequest? {
        val raw = context.settingsStore.data.first()[KEY_WITHDRAWN_SUPERVISION_REQUESTS] ?: return null
        return decodeWithdrawnRequests(raw)
            .matchingWithdrawnRequest(supervisorPubkey, requestedAt, System.currentTimeMillis())
    }

    /** Drop a registration once its accept has been answered, so the next one can match. */
    suspend fun removeWithdrawnSupervisionRequest(supervisorPubkey: String, requestedAt: Long) {
        context.settingsStore.edit { prefs ->
            val remaining = decodeWithdrawnRequests(prefs[KEY_WITHDRAWN_SUPERVISION_REQUESTS])
                .filterNot { it.supervisorPubkey.equals(supervisorPubkey, ignoreCase = true) && it.requestedAt == requestedAt }
            if (remaining.isEmpty()) prefs.remove(KEY_WITHDRAWN_SUPERVISION_REQUESTS)
            else prefs[KEY_WITHDRAWN_SUPERVISION_REQUESTS] = Json.encodeToString(remaining)
        }
    }

    /**
     * Forget every withdrawn registration that named [supervisorPubkey]. Removing a contact
     * calls this: a record for a contact this device no longer has can never match an accept
     * that matters, and it would keep that contact's key on disk.
     */
    suspend fun forgetWithdrawnSupervisionRequestsFor(supervisorPubkey: String) {
        context.settingsStore.edit { prefs ->
            val remaining = forgottenWithdrawnRequests(
                decodeWithdrawnRequests(prefs[KEY_WITHDRAWN_SUPERVISION_REQUESTS]),
                supervisorPubkey
            )
            if (remaining.isEmpty()) prefs.remove(KEY_WITHDRAWN_SUPERVISION_REQUESTS)
            else prefs[KEY_WITHDRAWN_SUPERVISION_REQUESTS] = Json.encodeToString(remaining)
        }
    }

    /**
     * Persist a supervisor-approved release BEFORE the flags are cleared. A process death in
     * between then leaves this marker, and [applyPendingSupervisionRelease] finishes the
     * release on the next start instead of the device staying gated while the supervisor
     * already considers it released.
     */
    suspend fun markSupervisionReleaseApproved() {
        context.settingsStore.edit { it[KEY_SUPERVISION_RELEASE_APPROVED] = true }
    }

    /**
     * The registration request for [supervisorPubkey] / [requestedAt] was published; a restart
     * must not send it again. Returns false without writing when the pending request has since
     * been withdrawn or replaced, so a late publish cannot mark a newer request as sent.
     */
    suspend fun markSupervisionRequestSent(supervisorPubkey: String, requestedAt: Long): Boolean {
        var marked = false
        context.settingsStore.edit { prefs ->
            if (prefs[KEY_SUPERVISION_PENDING] != true ||
                prefs[KEY_SUPERVISION_REQUEST_SENT] == true ||
                prefs[KEY_SUPERVISOR_PUBKEY] != supervisorPubkey ||
                (prefs[KEY_SUPERVISION_REQUESTED_AT] ?: 0L) != requestedAt
            ) return@edit
            prefs[KEY_SUPERVISION_REQUEST_SENT] = true
            marked = true
        }
        return marked
    }

    /**
     * Applies an approved release whose clearing was interrupted (or never started), in one
     * atomic edit. Returns true when a release was applied. Idempotent: with no marker this
     * writes nothing and reports false.
     */
    suspend fun applyPendingSupervisionRelease(): Boolean {
        var applied = false
        context.settingsStore.edit { prefs ->
            if (prefs[KEY_SUPERVISION_RELEASE_APPROVED] != true) return@edit
            clearSupervisionState(prefs)
            applied = true
        }
        return applied
    }

    suspend fun setGlobalScheduleRules(rules: List<ScheduleRule>) {
        context.settingsStore.edit { it[KEY_GLOBAL_SCHEDULE_RULES] = Json.encodeToString(rules) }
    }

    suspend fun getRecentEventIds(): Set<String> {
        val raw = context.settingsStore.data.first()[KEY_RECENT_EVENT_IDS] ?: return emptySet()
        return parsePreferenceSet(raw)
    }

    suspend fun saveRecentEventIds(ids: Set<String>) {
        // The snapshot is already bounded by the dedup cache's global cap (2,000); the take()
        // below is only a defensive backstop for a caller that passes a larger set. The set is
        // grouped by sender, not ordered by age, so the cap cannot mean "the newest N" - it just
        // keeps the write bounded.
        val trimmed = ids.take(MAX_PERSISTED_EVENT_IDS)
        context.settingsStore.edit { it[KEY_RECENT_EVENT_IDS] = trimmed.joinToString(",") }
    }

    /**
     * Circles the local user has explicitly left, keyed by circle id, as a live flow. Each record
     * keeps the owner we knew and when we left, so an incoming message for one of these is ignored
     * unless it is a newer message from that same owner (see
     * [com.locapeer.subscriber.HeartbeatReceiver], which reads these on circle messages only). Stored as a comma-separated string of
     * `id:creator:leftAt` entries; circle ids are UUIDs so they contain neither a comma nor a colon.
     */
    val leftCircles: Flow<Map<String, LeftCircle>> = context.settingsStore.data
        .map { prefs -> decodeLeftCircles(prefs[KEY_LEFT_CIRCLE_IDS]) }
        .distinctUntilChanged()

    suspend fun addLeftCircle(circleId: String, creatorPubkey: String, controlVersion: Long? = null) {
        // Every way a circle leaves this device (delete, leave, disband, a received disband)
        // records it here, so its message notification is cleared here too (tapping it would
        // open a circle that no longer exists), and so is its mute setting.
        com.locapeer.util.AppNotifications.cancelConversation(context, circleId)
        context.settingsStore.edit {
            val current = decodeLeftCircles(it[KEY_LEFT_CIRCLE_IDS]).toMutableMap()
            current[circleId] = LeftCircle(
                circleId = circleId,
                creatorPubkey = creatorPubkey.lowercase(),
                leftAt = System.currentTimeMillis() / 1000,
                controlVersion = controlVersion
            )
            it[KEY_LEFT_CIRCLE_IDS] = encodeLeftCircles(current.values)
            setMuted(it, circleMuteKey(circleId), muted = false)
        }
    }

    suspend fun removeLeftCircle(circleId: String) {
        context.settingsStore.edit {
            val current = decodeLeftCircles(it[KEY_LEFT_CIRCLE_IDS]).toMutableMap()
            if (current.remove(circleId) != null) {
                it[KEY_LEFT_CIRCLE_IDS] = encodeLeftCircles(current.values)
            }
        }
    }

    /**
     * Disband notices that arrived for a circle this device did not hold yet (the control
     * catch-up can replay one before the message catch-up delivers the circle). Same encoding as
     * [leftCircles]: [LeftCircle.creatorPubkey] is the notice's signed sender and
     * [LeftCircle.leftAt] its event time. The receiver applies one only when the circle turns out
     * to be that sender's, so a member can't use a notice to block someone else's circle.
     */
    val pendingCircleDisbands: Flow<Map<String, LeftCircle>> = context.settingsStore.data
        .map { prefs -> decodeLeftCircles(prefs[KEY_PENDING_CIRCLE_DISBANDS]) }
        .distinctUntilChanged()

    suspend fun addPendingCircleDisband(circleId: String, senderPubkey: String, createdAt: Long, controlVersion: Long? = null) {
        context.settingsStore.edit {
            val current = decodeLeftCircles(it[KEY_PENDING_CIRCLE_DISBANDS]).toMutableMap()
            current[circleId] = LeftCircle(circleId, senderPubkey.lowercase(), createdAt, controlVersion)
            it[KEY_PENDING_CIRCLE_DISBANDS] = encodeLeftCircles(current.values)
        }
    }

    suspend fun removePendingCircleDisband(circleId: String) {
        context.settingsStore.edit {
            val current = decodeLeftCircles(it[KEY_PENDING_CIRCLE_DISBANDS]).toMutableMap()
            if (current.remove(circleId) != null) {
                it[KEY_PENDING_CIRCLE_DISBANDS] = encodeLeftCircles(current.values)
            }
        }
    }

    /**
     * Contacts whose announced pauses are ignored when evaluating missed-location alerts. Stored as the set that turned the option off, so the default (on) needs no
     * entry and a new contact is respected from the start. Lives here rather than in the
     * database because it is one small per-contact flag, like the quiet-period hints.
     */
    val plannedPausesNotRespected: Flow<Set<String>> = context.settingsStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs ->
            prefs[KEY_PAUSES_NOT_RESPECTED]?.let(::parsePreferenceSet).orEmpty()
        }
        // DataStore re-emits on every unrelated write (dedup ids, epochs), so an unchanged set
        // would otherwise rebuild the missed-heartbeat decision each time.
        .distinctUntilChanged()

    /** Store or clear this contact's opt-out from respecting an announced pause. */
    suspend fun setRespectPlannedPauses(peerDeviceId: String, respect: Boolean) {
        context.settingsStore.edit { prefs ->
            val current = parsePreferenceSet(prefs[KEY_PAUSES_NOT_RESPECTED].orEmpty())
            if (respect) current.remove(peerDeviceId) else current.add(peerDeviceId)
            if (current.isEmpty()) prefs.remove(KEY_PAUSES_NOT_RESPECTED)
            else prefs[KEY_PAUSES_NOT_RESPECTED] = current.joinToString(",")
        }
    }

    /** True when the contact's announced pause can hold back a missed-location alert. */
    suspend fun respectsPlannedPauses(peerDeviceId: String): Boolean =
        peerDeviceId !in plannedPausesNotRespected.first()

    companion object {
        // Conversation mute keys: contact ids and circle ids could conceptually collide, so each
        // gets its own prefix before the id. Both are opaque unique strings from other tables.
        private const val MUTE_KEY_PREFIX_PEER = "peer:"
        private const val MUTE_KEY_PREFIX_CIRCLE = "circle:"
        fun peerMuteKey(deviceId: String): String = MUTE_KEY_PREFIX_PEER + deviceId
        fun circleMuteKey(circleId: String): String = MUTE_KEY_PREFIX_CIRCLE + circleId
    }

    /**
     * Conversation ids the user muted, as a live flow. Muted chats / circles still receive and
     * store messages; only the system notification for a new message in them is suppressed.
     * Stored as a comma-separated list of prefixed keys (see [peerMuteKey] / [circleMuteKey]).
     */
    val mutedConversationIds: Flow<Set<String>> = context.settingsStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs ->
            prefs[KEY_MUTED_CONVERSATIONS]?.let(::parsePreferenceSet).orEmpty()
        }
        .distinctUntilChanged()

    suspend fun setConversationMuted(muteKey: String, muted: Boolean) {
        context.settingsStore.edit { setMuted(it, muteKey, muted) }
    }

    private fun setMuted(prefs: MutablePreferences, muteKey: String, muted: Boolean) {
        val current = parsePreferenceSet(prefs[KEY_MUTED_CONVERSATIONS].orEmpty())
        if (muted) current.add(muteKey) else current.remove(muteKey)
        prefs[KEY_MUTED_CONVERSATIONS] = current.joinToString(",")
    }

    /**
     * Supervisor side: devices this user invited to be supervised (kind 1061) that have not yet
     * accepted. The supervise switch turns on as soon as the invite is sent, so without this the
     * supervisor could not tell an unanswered invite from supervision actually in force. Cleared
     * when the device's registration arrives (it accepted), on a decline, or when the switch is
     * turned off or the contact removed.
     */
    val supervisionInvitesAwaiting: Flow<Set<String>> = context.settingsStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs -> prefs[KEY_SUPERVISION_INVITES_AWAITING]?.let(::parsePreferenceSet).orEmpty() }
        .distinctUntilChanged()

    suspend fun setSupervisionInviteAwaiting(deviceId: String, awaiting: Boolean) {
        context.settingsStore.edit { prefs ->
            val current = parsePreferenceSet(prefs[KEY_SUPERVISION_INVITES_AWAITING].orEmpty())
            if (awaiting) current.add(deviceId) else current.remove(deviceId)
            if (current.isEmpty()) prefs.remove(KEY_SUPERVISION_INVITES_AWAITING)
            else prefs[KEY_SUPERVISION_INVITES_AWAITING] = current.joinToString(",")
        }
    }

    /**
     * Supervisor side: when supervision of [deviceId] last began here (epoch seconds): the invite
     * was sent, or the device's request was accepted. 0 when unknown. An answer older than this
     * belongs to an earlier supervision.
     */
    suspend fun supervisionStartedAt(deviceId: String): Long =
        startTimes(context.settingsStore.data.first())[deviceId] ?: 0L

    /** Records [supervisionStartedAt], or forgets it when [epochSeconds] is null. */
    suspend fun setSupervisionStartedAt(deviceId: String, epochSeconds: Long?) {
        context.settingsStore.edit { prefs ->
            val current = startTimes(prefs).toMutableMap()
            if (epochSeconds == null) current.remove(deviceId) else current[deviceId] = epochSeconds
            if (current.isEmpty()) prefs.remove(KEY_SUPERVISION_STARTED_AT)
            else prefs[KEY_SUPERVISION_STARTED_AT] = Json.encodeToString<Map<String, Long>>(current)
        }
    }

    private fun startTimes(prefs: Preferences): Map<String, Long> =
        prefs[KEY_SUPERVISION_STARTED_AT]?.let {
            runCatching { Json.decodeFromString<Map<String, Long>>(it) }.getOrNull()
        }.orEmpty()

    suspend fun updateIntervals(
        stationary: Int? = null,
        walking: Int? = null,
        running: Int? = null,
        cycling: Int? = null,
        driving: Int? = null,
        lowBattery: Int? = null
    ) {
        context.settingsStore.edit { prefs ->
            stationary?.let { prefs[KEY_STATIONARY_INTERVAL] = it }
            walking?.let { prefs[KEY_WALKING_INTERVAL] = it }
            running?.let { prefs[KEY_RUNNING_INTERVAL] = it }
            cycling?.let { prefs[KEY_CYCLING_INTERVAL] = it }
            driving?.let { prefs[KEY_DRIVING_INTERVAL] = it }
            lowBattery?.let { prefs[KEY_LOW_BATTERY_INTERVAL] = it }
        }
    }

    suspend fun resetIntervals() {
        context.settingsStore.edit { prefs ->
            prefs.remove(KEY_STATIONARY_INTERVAL)
            prefs.remove(KEY_WALKING_INTERVAL)
            prefs.remove(KEY_RUNNING_INTERVAL)
            prefs.remove(KEY_CYCLING_INTERVAL)
            prefs.remove(KEY_DRIVING_INTERVAL)
            prefs.remove(KEY_LOW_BATTERY_INTERVAL)
        }
    }
}

internal fun isStorableRelay(url: String): Boolean =
    ',' !in url && url.none(Char::isWhitespace) && com.locapeer.nostr.isValidRelayUrl(url)

internal fun cleanRelayUrls(urls: Collection<String>): List<String> =
    urls.map { it.trim() }.filter(::isStorableRelay).distinct()

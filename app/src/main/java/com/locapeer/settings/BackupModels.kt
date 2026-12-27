package com.locapeer.settings

import com.locapeer.sharing.ScheduleRule
import kotlinx.serialization.Serializable

enum class BackupSection { PRIVATE_KEY, CONTACTS, GEOFENCES, SETTINGS }

@Serializable
data class LocaPeerBackup(
    val version: Int = 3,
    /** Base64-encoded encrypted backup payload (AES-GCM). Only present if encrypted. */
    val ciphertext: String? = null,
    /** Base64-encoded 12-byte IV for GCM. */
    val iv: String? = null,
    /** Base64-encoded 16-byte salt for PBKDF2. */
    val salt: String? = null,
    // Original fields below are null when 'ciphertext' is present
    val privateKeyHex: String? = null,
    val contacts: List<ContactBackup>? = null,
    val geofences: List<GeofenceBackup>? = null,
    val geofenceAssignments: List<GeofenceAssignmentBackup>? = null,
    /** Absent from backups made before arrivals could be announced. */
    val geofenceAnnouncements: List<GeofenceAnnouncementBackup>? = null,
    val settings: SettingsBackup? = null,
)

@Serializable
data class ContactBackup(
    val deviceId: String,
    val displayName: String,
    val publicKeyHex: String,
    val relayUrl: String,
    val locationRole: String = "SEND_RECEIVE",
    val messagingEnabled: Boolean = true,
    val addedAt: Long? = null,
    val isArchived: Boolean = false,
    val archivedAt: Long = 0,
    val sharingConfig: SharingConfigBackup? = null,
    /** Null when the contact has no proximity alert, or the backup predates this field. */
    val proximityAlert: ProximityAlertBackup? = null
)

@Serializable
data class ProximityAlertBackup(
    val radiusMetres: Int,
    val active: Boolean,
    val scheduleRules: String = "[]",
    val reportAtStart: Boolean = false
)

@Serializable
data class SharingConfigBackup(
    val sharingEnabled: Boolean,
    val precisionMode: String,
    val scheduleRulesJson: String,
    val isSosContact: Boolean,
    val retentionDaysLocation: Int,
    val retentionDaysMessages: Int,
    val isMySupervised: Boolean = false,
    val notifyOnMissedHeartbeat: Boolean = false,
    /**
     * Optional so that backups created before the temp-share feature round-trip
     * without losing it silently: restore with the field absent is treated as
     * "no active temp share", which matches the prior absence of the column.
     */
    val temporaryShareEndsAtEpochSeconds: Long? = null
)

@Serializable
data class GeofenceBackup(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radiusMetres: Int,
    /** Polygon ring (`com.locapeer.util.GeofencePolygon`); absent/null for a circle. */
    val polygon: String? = null,
    /** `com.locapeer.geofence.GeofenceColor` id; older backups lack it and get the default colour. */
    val color: String? = null
)

@Serializable
data class GeofenceAssignmentBackup(
    val id: String,
    val geofenceId: String,
    val trackedDeviceId: String,
    val triggerOn: String,
    val active: Boolean,
    /** JSON-encoded schedule rules; older backups lack this field and default to always-on. */
    val scheduleRules: String = "[]",
    val reportAtStart: Boolean = false
)

@Serializable
data class GeofenceAnnouncementBackup(
    val geofenceId: String,
    val recipientDeviceId: String,
    val triggerOn: String,
    val scheduleRules: String = "[]"
)

@Serializable
data class SettingsBackup(
    val displayName: String,
    val stationaryIntervalMinutes: Int,
    val walkingIntervalMinutes: Int,
    val runningIntervalMinutes: Int,
    val cyclingIntervalMinutes: Int,
    val drivingIntervalMinutes: Int,
    val lowBatteryIntervalMinutes: Int,
    val navTabIds: List<String>,
    val startRoute: String,
    val pinColor: String = "",
    val localLocationRetentionDays: Int = 90,
    val localMessageRetentionDays: Int = 90,
    val historyMinDistanceMeters: Int = 0,
    val historyMaxAccuracyMeters: Int = 0,
    val sendMaxAccuracyMeters: Int = 0,
    val heartbeatEnabled: Boolean = true,
    val onboardingComplete: Boolean = true,
    val globalScheduleRules: List<ScheduleRule> = emptyList(),
    val useImperialSpeed: Boolean = false,
    val use24HourTime: Boolean = true,
    val useImperialElevation: Boolean = false,
    val useImperialDistance: Boolean = false,
    val notifyOnTrackingAlerts: Boolean = false,
    val notifyWhenWatched: Boolean? = null,
    val reverseGeocodingEnabled: Boolean = false,
    /**
     * Selected in-app language as a BCP-47 tag ("" = follow system). Null on backups
     * made before this field existed, in which case the language is left unchanged on
     * restore. The app locale lives outside AppSettings (AppCompatDelegate), so it is
     * captured and reapplied explicitly here.
     */
    val appLanguageTag: String? = null,
    // Everything from here on is nullable so v3 backups round-trip without silently
    // resetting settings to defaults: a null means "not in this backup", never "off".
    val themeMode: String? = null,
    val useDynamicColor: Boolean? = null,
    /** Own chat bubble colour, a [com.locapeer.ui.theme.BubbleColor] id. */
    val bubbleColor: String? = null,
    val appLockEnabled: Boolean? = null,
    val appLockTimeoutSeconds: Int? = null,
    val mapStartingPoint: String? = null,
    val mapStartZoom: Double? = null,
    val mapFixedLat: Double? = null,
    val mapFixedLng: Double? = null,
    val pinEmoji: String? = null,
    val mapRotationEnabled: Boolean? = null,
    /** The map's style, a [ThemeMode] name: SYSTEM follows the phone. */
    val mapStyle: String? = null,
    val mapTilted: Boolean? = null,
    val showGeofencesOnMap: Boolean? = null,
    val allowLiveBoost: Boolean? = null,
    val liveUpdateIntervalSeconds: Int? = null,
    val disabledRelayUrls: List<String>? = null,
    val customRelays: List<String>? = null,
    val readReceiptsEnabled: Boolean? = null,
    val typingIndicatorEnabled: Boolean? = null,
    val messageNotificationsEnabled: Boolean? = null,
    val alertNotificationsEnabled: Boolean? = null,
    val quietHoursEnabled: Boolean? = null,
    val quietStartMinute: Int? = null,
    val quietEndMinute: Int? = null
)

/** Outcome message shown in the Keys & Backup card; [isError] drives its colour. */
data class BackupResult(val message: String, val isError: Boolean = false)

/** Parsed backup file ready for selective restore. */
data class PendingRestore(
    val backup: LocaPeerBackup,
    val availableSections: Set<BackupSection>,
    val requiresPassword: Boolean = false
)

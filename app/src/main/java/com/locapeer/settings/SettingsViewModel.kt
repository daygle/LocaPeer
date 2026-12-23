package com.locapeer.settings

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.locapeer.beacon.HeartbeatService
import com.locapeer.beacon.ACTION_STOP
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.invite.InviteData
import com.locapeer.invite.QrCodeGenerator
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.TempShareExpiryWorker
import com.locapeer.supervised.SupervisedModeManager
import com.locapeer.util.launchToCompletion
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

private const val TAG = "SettingsViewModel"

/** How long the erase flow waits for the supervisor wipe notice before it closes the database. */
private const val WIPE_NOTICE_TIMEOUT_MS = 5_000L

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
    val sharingConfig: SharingConfigBackup? = null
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
    val polygon: String? = null
)

@Serializable
data class GeofenceAssignmentBackup(
    val id: String,
    val geofenceId: String,
    val trackedDeviceId: String,
    val triggerOn: String,
    val active: Boolean,
    /** JSON-encoded schedule rules; older backups lack this field and default to always-on. */
    val scheduleRules: String = "[]"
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

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val peerDao: PeerDao,
    private val geofenceDao: GeofenceDao,
    private val geofenceAssignmentDao: com.locapeer.data.dao.GeofenceAssignmentDao,
    private val geofenceAnnouncementDao: com.locapeer.data.dao.GeofenceAnnouncementDao,
    private val heartbeatDao: HeartbeatDao,
    private val messageDao: MessageDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val sharingConfigDao: com.locapeer.data.dao.PeerSharingConfigDao,
    private val qrGenerator: QrCodeGenerator,
    private val supervisedModeManager: SupervisedModeManager,
    private val changeReporter: com.locapeer.supervised.SupervisionChangeReporter,
    private val workManager: WorkManager,
    private val appDatabase: com.locapeer.data.AppDatabase,
    private val proximityStateStore: com.locapeer.proximity.ProximityStateStore,
    private val pauseNotifier: com.locapeer.sharing.SharingPauseNotifier,
    private val relayClient: com.locapeer.nostr.NostrRelayClient,
) : ViewModel() {

    val unlockState = supervisedModeManager.unlockState
    /** Progress of the "turn supervised mode off" request the supervisor must answer. */
    val disableState = supervisedModeManager.disableState

    // No authorization decision can be made until DataStore has emitted the real settings.
    val supervisionSettings: StateFlow<AppSettings?> = prefs.settings
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    val settings: StateFlow<AppSettings> = prefs.settings
        .stateIn(viewModelScope, SharingStarted.Lazily, AppSettings())

    val peers = peerDao.getAllPeers()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val activeTempShares: StateFlow<List<Pair<PeerEntity, PeerSharingConfig>>> = combine(
        peerDao.getAllPeers().distinctUntilChanged(),
        sharingConfigDao.observeAll().distinctUntilChanged()
    ) { peers, configs ->
        val nowSec = System.currentTimeMillis() / 1000L
        val configMap = configs.associateBy { it.peerDeviceId }
        peers.mapNotNull { peer ->
            val cfg = configMap[peer.deviceId]
            if (cfg != null && ((cfg.temporaryShareEndsAtEpochSeconds ?: 0L) > nowSec)) {
                peer to cfg
            } else null
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _publicKeyHex = MutableStateFlow("")
    val publicKeyHex: StateFlow<String> = _publicKeyHex

    private val _profileQr = MutableStateFlow<Bitmap?>(null)
    val profileQr: StateFlow<Bitmap?> = _profileQr

    /** The latest profile rebuild; a newer one replaces it so an older result can't land last. */
    private var profileJob: kotlinx.coroutines.Job? = null

    /** Prevents a second tap on Restore from starting a concurrent restore pass. */
    private val restoreInProgress = AtomicBoolean(false)

    init {
        // The QR advertises one of our enabled relays, so rebuild it whenever the relay list or
        // its enabled set changes (the first emission is the initial build).
        viewModelScope.launch {
            prefs.settings.map { it.customRelays to it.disabledRelayUrls }
                .distinctUntilChanged()
                .collect { refreshProfile() }
        }
    }

    /** Recompute the displayed public key and profile QR from the current identity and settings.
     *  Must be called after anything that changes the keypair or display name (e.g. a restore). */
    private fun refreshProfile() {
        profileJob?.cancel()
        profileJob = viewModelScope.launch {
            try {
                val (_, pubHex) = keyManager.ensureKeypair()
                _publicKeyHex.value = pubHex
                val s = prefs.settings.first()
                val json = Json.encodeToString(
                    InviteData(
                        publicKeyHex = pubHex,
                        displayName = s.displayName,
                        relayUrl = relayClient.advertisedRelay(),
                        deviceId = pubHex
                    )
                )
                _profileQr.value = withContext(Dispatchers.Default) { qrGenerator.generate(json) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to refresh profile", e)
            }
        }
    }

    fun updateDisplayName(name: String) {
        launchToCompletion {
            val cleaned = name.trim().take(com.locapeer.onboarding.MAX_OWN_DISPLAY_NAME_CHARS)
            if (cleaned.isEmpty()) return@launchToCompletion
            prefs.updateDisplayName(cleaned)
            refreshProfile()
        }
    }

    fun setPinColor(hex: String) {
        viewModelScope.launch { prefs.setPinColor(hex) }
    }

    fun setHeartbeatEnabled(enabled: Boolean) {
        launchToCompletion { applyHeartbeatEnabled(enabled) }
    }

    /** Applies the location-sharing switch and waits for the service start. Returns false when
     *  the change was refused (supervised lock or missing permission). */
    private suspend fun applyHeartbeatEnabled(enabled: Boolean): Boolean {
        // While supervised, location must keep reaching the supervisor: pause, the share
        // switch, the schedule and precision toward them are locked, and this switch stops
        // location to everyone, so it is locked the same way (a restored backup included).
        if (!enabled && prefs.settings.first().supervisionActive) {
            Log.w(TAG, "Refusing to turn location sharing off while supervised")
            return false
        }
        if (enabled) {
            val hasLocation = context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                             context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasLocation) {
                Log.e(TAG, "Cannot enable heartbeat: location permission not granted")
                return false
            }
        }

        prefs.setHeartbeatEnabled(enabled)
        // Contacts we share with (paused ones already know) can hold back their
        // missed-update alerts while sharing is off.
        val paused = sharingConfigDao.getAll().filter { !it.sharingEnabled }.mapTo(HashSet()) { it.peerDeviceId }
        pauseNotifier.notify(
            peerDao.getPeersReceivingMyLocation().first().map { it.deviceId }.filter { it !in paused },
            if (enabled) 0L else com.locapeer.sharing.SharingSchedule.QUIET_INDEFINITELY
        )
        // Switching off needs no command: the running service sees the setting change and
        // stops itself unless an SOS is active. ACTION_STOP would also end that SOS, and an
        // emergency must keep reaching SOS contacts with sharing off.
        if (enabled) {
            try {
                val intent = Intent(context, HeartbeatService::class.java)
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // An OS refusal (e.g. background FGS restriction) must not crash the screen.
                Log.w(TAG, "Could not start heartbeat service", e)
            }
        }
        return true
    }

    fun setMapStartZoom(zoom: Double) {
        viewModelScope.launch { prefs.setMapStartZoom(zoom) }
    }

    fun setMapStartingPoint(mode: String) {
        viewModelScope.launch { prefs.setMapStartingPoint(mode) }
    }

    fun setMapFixedLocation(lat: Double, lng: Double) {
        viewModelScope.launch { prefs.setMapFixedLocation(lat, lng) }
    }

    fun clearLocationHistory() {
        // Rejected readings live in the same table, so this clears them too.
        launchToCompletion { heartbeatDao.deleteAll() }
    }

    fun clearMessageHistory() {
        launchToCompletion {
            messageDao.deleteAll()
            // Reactions on the wiped rows would otherwise linger as orphans.
            messageReactionDao.deleteOrphans()
            // Decrypted attachments and voice notes staged for viewers go with the messages.
            com.locapeer.messaging.MediaCache.clearDecryptedMedia(context)
        }
    }

    fun exportPrivateKey(onKey: (String) -> Unit) {
        viewModelScope.launch {
            val key = try {
                keyManager.exportPrivateKeyHex()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The Keystore can be briefly unavailable; the identity itself is intact.
                Log.e(TAG, "Could not read the private key", e)
                _backupResult.value =
                    BackupResult(context.getString(com.locapeer.R.string.scan_error_unknown), isError = true)
                return@launch
            }
            onKey(key)
        }
    }

    fun exportBackup(uri: Uri, sections: Set<BackupSection>, password: String? = null) {
        // Runs to completion even if the user leaves the screen during the few seconds of key
        // derivation: the file picker has already created the target file, and a cancelled
        // export would leave an empty file there that looks like a saved backup.
        launchToCompletion {
            try {
                // Never write the raw private key to an unencrypted file. The export lands
                // wherever the user's file picker points (Downloads, a cloud folder), and a
                // plaintext key there is a full identity + history compromise. Password
                // encryption already exists below; require it whenever the key is included.
                if (BackupSection.PRIVATE_KEY in sections && password.isNullOrBlank()) {
                    _backupResult.value = BackupResult(
                        context.getString(com.locapeer.R.string.backup_key_needs_password),
                        isError = true
                    )
                    return@launchToCompletion
                }
                val s = prefs.settings.first()
                val plainBackup = LocaPeerBackup(
                    privateKeyHex = if (BackupSection.PRIVATE_KEY in sections)
                        keyManager.exportPrivateKeyHex() else null,
                    contacts = if (BackupSection.CONTACTS in sections) {
                        val sharingConfigs = sharingConfigDao.getAll().associateBy { it.peerDeviceId }
                        peerDao.getAllPeers().first().map { p ->
                            val cfg = sharingConfigs[p.deviceId]
                            ContactBackup(
                                deviceId = p.deviceId,
                                displayName = p.displayName,
                                publicKeyHex = p.publicKeyHex,
                                relayUrl = p.relayUrl,
                                locationRole = p.locationRole,
                                messagingEnabled = p.messagingEnabled,
                                addedAt = p.addedAt,
                                isArchived = p.isArchived,
                                archivedAt = p.archivedAt,
                                sharingConfig = cfg?.let {
                                    SharingConfigBackup(
                                        sharingEnabled = it.sharingEnabled,
                                        precisionMode = it.precisionMode,
                                        scheduleRulesJson = it.scheduleRulesJson,
                                        isSosContact = it.isSosContact,
                                        retentionDaysLocation = it.retentionDaysLocation,
                                        retentionDaysMessages = it.retentionDaysMessages,
                                        // Never exported as a live value: restore does not
                                        // apply it (see BackupValidation.sharingConfig), because
                                        // it comes from the approval handshake, not from a file.
                                        isMySupervised = false,
                                        notifyOnMissedHeartbeat = it.notifyOnMissedHeartbeat,
                                        temporaryShareEndsAtEpochSeconds = it.temporaryShareEndsAtEpochSeconds
                                    )
                                }
                            )
                        }
                    } else null,
                    geofences = if (BackupSection.GEOFENCES in sections)
                        geofenceDao.getAllGeofences().first().map { g ->
                            GeofenceBackup(g.id, g.name, g.lat, g.lng, g.radiusMetres, polygon = g.polygon)
                        } else null,
                    geofenceAssignments = if (BackupSection.GEOFENCES in sections)
                        geofenceAssignmentDao.observeAll().first().map { a ->
                            GeofenceAssignmentBackup(a.id, a.geofenceId, a.trackedDeviceId, a.triggerOn, a.active, a.scheduleRules)
                        } else null,
                    geofenceAnnouncements = if (BackupSection.GEOFENCES in sections)
                        geofenceAnnouncementDao.observeAll().first().map { a ->
                            GeofenceAnnouncementBackup(a.geofenceId, a.recipientDeviceId, a.triggerOn, a.scheduleRules)
                        } else null,
                    settings = if (BackupSection.SETTINGS in sections)
                        SettingsBackup(
                            displayName = s.displayName,
                            stationaryIntervalMinutes = s.stationaryIntervalMinutes,
                            walkingIntervalMinutes = s.walkingIntervalMinutes,
                            runningIntervalMinutes = s.runningIntervalMinutes,
                            cyclingIntervalMinutes = s.cyclingIntervalMinutes,
                            drivingIntervalMinutes = s.drivingIntervalMinutes,
                            lowBatteryIntervalMinutes = s.lowBatteryIntervalMinutes,
                            navTabIds = s.navTabIds,
                            startRoute = s.startRoute,
                            pinColor = s.pinColor,
                            localLocationRetentionDays = s.localLocationRetentionDays,
                            localMessageRetentionDays = s.localMessageRetentionDays,
                            historyMinDistanceMeters = s.historyMinDistanceMeters,
                            historyMaxAccuracyMeters = s.historyMaxAccuracyMeters,
                            sendMaxAccuracyMeters = s.sendMaxAccuracyMeters,
                            heartbeatEnabled = s.heartbeatEnabled,
                            onboardingComplete = s.onboardingComplete,
                            globalScheduleRules = s.globalScheduleRules,
                            useImperialSpeed = s.useImperialSpeed,
                            use24HourTime = s.use24HourTime,
                            useImperialElevation = s.useImperialElevation,
                            useImperialDistance = s.useImperialDistance,
                            notifyOnTrackingAlerts = s.notifyOnTrackingAlerts,
                            notifyWhenWatched = s.notifyWhenWatched,
                            reverseGeocodingEnabled = s.reverseGeocodingEnabled,
                            appLanguageTag = AppLanguage.current().tag,
                            themeMode = s.themeMode,
                            useDynamicColor = s.useDynamicColor,
                            bubbleColor = s.bubbleColor,
                            appLockEnabled = s.appLockEnabled,
                            appLockTimeoutSeconds = s.appLockTimeoutSeconds,
                            mapStartingPoint = s.mapStartingPoint,
                            mapStartZoom = s.mapStartZoom,
                            mapFixedLat = s.mapFixedLat,
                            mapFixedLng = s.mapFixedLng,
                            showGeofencesOnMap = s.showGeofencesOnMap,
                            allowLiveBoost = s.allowLiveBoost,
                            liveUpdateIntervalSeconds = s.liveUpdateIntervalSeconds,
                            disabledRelayUrls = s.disabledRelayUrls.toList(),
                            customRelays = s.customRelays,
                            readReceiptsEnabled = s.readReceiptsEnabled,
                            typingIndicatorEnabled = s.typingIndicatorEnabled,
                            messageNotificationsEnabled = s.messageNotificationsEnabled,
                            alertNotificationsEnabled = s.alertNotificationsEnabled,
                            quietHoursEnabled = s.quietHoursEnabled,
                            quietStartMinute = s.quietStartMinute,
                            quietEndMinute = s.quietEndMinute
                        ) else null
                )

                // PBKDF2 at 600k iterations takes seconds on a phone: run it (and the
                // serialisation) on Default, never on the main thread viewModelScope uses.
                val json = withContext(Dispatchers.Default) {
                    val finalBackup = if (!password.isNullOrBlank()) {
                        val plainJson = jsonExport.encodeToString(plainBackup)
                        val random = java.security.SecureRandom()
                        val salt = ByteArray(16).also { random.nextBytes(it) }
                        val iv = ByteArray(12).also { random.nextBytes(it) }
                        val key = crypto.deriveBackupKey(password, salt)
                        val encrypted = crypto.aesEncrypt(plainJson.toByteArray(Charsets.UTF_8), key, iv)
                        LocaPeerBackup(
                            version = 3,
                            ciphertext = android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP),
                            iv = android.util.Base64.encodeToString(iv, android.util.Base64.NO_WRAP),
                            salt = android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP)
                        )
                    } else {
                        plainBackup
                    }
                    jsonExport.encodeToString(finalBackup)
                }
                val written = withContext(Dispatchers.IO) {
                    // "wt" truncates: "w" alone can leave the tail of a longer file behind when
                    // the picker overwrites an existing backup, and the result would not parse.
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(json.toByteArray()) } != null
                }
                if (!written) {
                    _backupResult.value = BackupResult(context.getString(com.locapeer.R.string.backup_could_not_write_file), isError = true)
                    return@launchToCompletion
                }
                val parts = sections.joinToString(", ") { context.getString(sectionLabelRes(it)) }
                _backupResult.value = BackupResult(context.getString(
                    if (!password.isNullOrBlank()) com.locapeer.R.string.backup_saved_encrypted
                    else com.locapeer.R.string.backup_saved,
                    parts
                ))
            } catch (e: Exception) {
                // The exception text can name a local path or provider detail, so it is logged
                // only: the user sees a localized generic reason.
                Log.e(TAG, "Backup export failed", e)
                _backupResult.value = BackupResult(
                    context.getString(
                        com.locapeer.R.string.backup_failed,
                        context.getString(com.locapeer.R.string.scan_error_unknown)
                    ),
                    isError = true
                )
            }
        }
    }

    /** Parse backup file and return a PendingRestore so the UI can show a section picker. */
    fun loadBackupForRestore(uri: Uri) {
        _restorePasswordError.value = null
        viewModelScope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use {
                        com.locapeer.util.readCapped(it, MAX_BACKUP_BYTES).toString(Charsets.UTF_8)
                    }
                } ?: run {
                    _backupResult.value = BackupResult(context.getString(com.locapeer.R.string.backup_could_not_read_file), isError = true)
                    return@launch
                }
                val backup = withContext(Dispatchers.Default) { jsonImport.decodeFromString<LocaPeerBackup>(json) }

                // Unknown fields are ignored on decode, so restoring a file written by a
                // newer app would silently drop whatever this version does not understand.
                // Refuse instead, so the user updates rather than losing data quietly.
                if (backup.version > BACKUP_VERSION) {
                    _backupResult.value = BackupResult(
                        context.getString(com.locapeer.R.string.backup_newer_version),
                        isError = true
                    )
                    return@launch
                }

                if (backup.ciphertext != null) {
                    // This is an encrypted backup, we need a password before we can show available sections
                    _pendingRestore.value = PendingRestore(backup, emptySet(), requiresPassword = true)
                } else {
                    val available = buildSet {
                        if (backup.privateKeyHex != null) add(BackupSection.PRIVATE_KEY)
                        if (!backup.contacts.isNullOrEmpty()) add(BackupSection.CONTACTS)
                        if (!backup.geofences.isNullOrEmpty()) add(BackupSection.GEOFENCES)
                        if (backup.settings != null) add(BackupSection.SETTINGS)
                    }
                    _pendingRestore.value = PendingRestore(backup, available, requiresPassword = false)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Backup load failed", e)
                // The exception text can name a local path or provider detail, so it is logged
                // only here too (see exportBackup): the user sees the localized generic reason.
                _backupResult.value = BackupResult(
                    context.getString(
                        com.locapeer.R.string.backup_could_not_read,
                        context.getString(com.locapeer.R.string.scan_error_unknown)
                    ),
                    isError = true
                )
            }
        }
    }

    /** Attempts to decrypt an encrypted backup using the provided password. */
    fun decryptBackupForRestore(password: String) {
        val pending = _pendingRestore.value ?: return
        val backup = pending.backup
        if (backup.ciphertext == null || backup.iv == null || backup.salt == null) {
            // Encrypted envelope without one of its parts: no password can open it, so say so
            // instead of leaving the dialog open with nothing happening.
            _pendingRestore.value = null
            _backupResult.value = BackupResult(
                context.getString(com.locapeer.R.string.backup_corrupt),
                isError = true
            )
            return
        }

        viewModelScope.launch {
            try {
                // Base64 decoding can touch the entire backup. Keep it off the UI thread too.
                val decryptedJson = withContext(Dispatchers.Default) {
                    val salt = android.util.Base64.decode(backup.salt, android.util.Base64.NO_WRAP)
                    val iv = android.util.Base64.decode(backup.iv, android.util.Base64.NO_WRAP)
                    val ciphertext = android.util.Base64.decode(backup.ciphertext, android.util.Base64.NO_WRAP)
                    val key = crypto.deriveBackupKey(password, salt)
                    val decryptedBytes = crypto.aesDecrypt(ciphertext, key, iv)
                    String(decryptedBytes, Charsets.UTF_8)
                }

                val decryptedBackup = withContext(Dispatchers.Default) { jsonImport.decodeFromString<LocaPeerBackup>(decryptedJson) }
                if (decryptedBackup.version > BACKUP_VERSION) {
                    _pendingRestore.value = null
                    _backupResult.value = BackupResult(
                        context.getString(com.locapeer.R.string.backup_newer_version),
                        isError = true
                    )
                    return@launch
                }
                val available = buildSet {
                    if (decryptedBackup.privateKeyHex != null) add(BackupSection.PRIVATE_KEY)
                    if (!decryptedBackup.contacts.isNullOrEmpty()) add(BackupSection.CONTACTS)
                    if (!decryptedBackup.geofences.isNullOrEmpty()) add(BackupSection.GEOFENCES)
                    if (decryptedBackup.settings != null) add(BackupSection.SETTINGS)
                }
                _pendingRestore.value = PendingRestore(decryptedBackup, available, requiresPassword = false)
                _restorePasswordError.value = null
            } catch (e: Exception) {
                Log.w(TAG, "Backup decryption failed", e)
                _restorePasswordError.value = context.getString(com.locapeer.R.string.backup_incorrect_password)
            }
        }
    }

    private val _restorePasswordError = MutableStateFlow<String?>(null)
    val restorePasswordError: StateFlow<String?> = _restorePasswordError

    fun applyRestore(sections: Set<BackupSection>) {
        val pending = _pendingRestore.value ?: return
        if (!restoreInProgress.compareAndSet(false, true)) return
        // Runs to completion: leaving the screen mid-restore must not stop it between sections,
        // leaving some restored and others not, with no result shown.
        launchToCompletion {
            val backup = pending.backup
            val restored = mutableListOf<String>()
            val failed = mutableListOf<String>()
            // Tracked separately from the user-facing [restored] strings so the profile refresh
            // does not depend on message wording.
            var identityRestored = false
            var settingsRestored = false

            // Each section is restored independently so that one bad section (most commonly a
            // malformed private key in a hand-edited backup) does not discard the others the
            // user also selected, and a mid-way failure is reported rather than swallowed. The
            // outer try/finally guards against any unexpected error still clearing the pending
            // state so the UI can never get stuck on the section picker.
            try {
                val identityLabel = context.getString(com.locapeer.R.string.backup_section_private_key)
                if (BackupSection.PRIVATE_KEY in sections && backup.privateKeyHex != null) {
                    // Locale.ROOT: on a Turkish device lowercase() maps "I" to a dotless "ı",
                    // which would reject a key that is written in uppercase hex.
                    val key = backup.privateKeyHex.trim().lowercase(Locale.ROOT)
                    if (!PRIVATE_KEY_REGEX.matches(key)) {
                        Log.e(TAG, "Identity restore failed: private key must be 64 hex characters (0-9, a-f)")
                        failed += identityLabel
                    } else if (prefs.settings.first().supervisionActive) {
                        // A different identity would slip the device out from under the
                        // supervisor, whose unlock only covers changing settings. The manual
                        // path has the same backstop (see setHeartbeatEnabled).
                        Log.w(TAG, "Refusing to import an identity while supervised mode is active")
                        failed += identityLabel
                    } else {
                        try {
                            keyManager.importPrivateKey(key)
                            identityRestored = true
                            restored += identityLabel
                        } catch (e: Exception) {
                            Log.e(TAG, "Identity restore failed", e)
                            failed += identityLabel
                        }
                    }
                }
                if (BackupSection.CONTACTS in sections && backup.contacts != null) {
                    try {
                        // A contact row is keyed by its Nostr key; skip entries whose key is
                        // malformed or whose deviceId disagrees with it, which a hand-edited
                        // backup could otherwise use to point a contact at the wrong key.
                        // One clock reading for the whole section, so a restored temp share is
                        // judged against the same "now" as its retention clamp.
                        val restoreNowMs = System.currentTimeMillis()
                        val localSettings = prefs.settings.first()
                        val restoredTempShares = mutableListOf<Pair<String, Long>>()
                        val contactCount = appDatabase.withTransaction {
                            // Supervisions this device already approved. Restore merges into the
                            // existing rows, so writing the file's (always false) claim over one
                            // would revoke it while the other device still considers itself
                            // supervised and gets its requests rejected here.
                            val locallySupervised = sharingConfigDao.getAll()
                                .filter { it.isMySupervised }
                                .mapTo(HashSet()) { it.peerDeviceId.lowercase(Locale.ROOT) }
                            val validContacts = backup.contacts
                                .filter { c ->
                                    PUBKEY_REGEX.matches(c.publicKeyHex.lowercase(Locale.ROOT)) &&
                                        c.deviceId.equals(c.publicKeyHex, ignoreCase = true)
                                }
                                // Relay events carry lowercase pubkeys; store rows the same way.
                                // Roles, precision and schedules are also normalised here: a
                                // corrupted value must not grant EXACT sharing or an unknown
                                // role that the beacon would treat as "share everything".
                                .map { c ->
                                    val deviceId = c.deviceId.lowercase(Locale.ROOT)
                                    val isLocallySupervised = deviceId in locallySupervised
                                    c.copy(
                                        deviceId = deviceId,
                                        displayName = BackupValidation.contactName(c.displayName),
                                        publicKeyHex = c.publicKeyHex.lowercase(Locale.ROOT),
                                        locationRole = BackupValidation.locationRole(c.locationRole, isLocallySupervised),
                                        sharingConfig = c.sharingConfig?.let { sc ->
                                            BackupValidation.sharingConfig(
                                                sc,
                                                restoreNowMs,
                                                locallySupervised = isLocallySupervised
                                            )
                                        }
                                    )
                                }
                            if (validContacts.size != backup.contacts.size) {
                                Log.w(TAG, "Skipped ${backup.contacts.size - validContacts.size} malformed contact(s) in backup")
                            }
                            validContacts.forEach { c ->
                                // The file's URL wins when it is usable; otherwise the contact keeps
                                // the relay it is already reached on, exactly as an accepted request
                                // does. Empty means "no direct relay", never a URL that cannot open.
                                val existing = peerDao.getPeer(c.deviceId)
                                val relayUrl = BackupValidation.contactRelayUrl(c.relayUrl, existing?.relayUrl)
                                val role = BackupValidation.restoreSupervisorRole(
                                    restoredRole = c.locationRole,
                                    existingRole = existing?.locationRole,
                                    activeSupervisor = com.locapeer.sharing.isActiveSupervisor(
                                        localSettings.supervisionActive, localSettings.supervisorPubkey, c.publicKeyHex
                                    )
                                )
                                if (relayUrl.isBlank() && c.relayUrl.isNotBlank()) {
                                    Log.w(TAG, "Restored contact has no usable relay; storing no direct relay")
                                }
                                peerDao.upsertPeer(PeerEntity(
                                    deviceId = c.deviceId,
                                    displayName = c.displayName,
                                    publicKeyHex = c.publicKeyHex,
                                    relayUrl = relayUrl,
                                    locationRole = role,
                                    messagingEnabled = c.messagingEnabled,
                                    isArchived = c.isArchived,
                                    archivedAt = c.archivedAt,
                                    addedAt = c.addedAt ?: System.currentTimeMillis()
                                ))
                                c.sharingConfig?.let { sc ->
                                    sharingConfigDao.upsert(PeerSharingConfig(
                                        peerDeviceId = c.deviceId,
                                        sharingEnabled = sc.sharingEnabled,
                                        precisionMode = sc.precisionMode,
                                        scheduleRulesJson = sc.scheduleRulesJson,
                                        isSosContact = sc.isSosContact,
                                        isMySupervised = sc.isMySupervised,
                                        notifyOnMissedHeartbeat = sc.notifyOnMissedHeartbeat,
                                        retentionDaysLocation = sc.retentionDaysLocation,
                                        retentionDaysMessages = sc.retentionDaysMessages,
                                        temporaryShareEndsAtEpochSeconds = sc.temporaryShareEndsAtEpochSeconds
                                    ))
                                    sc.temporaryShareEndsAtEpochSeconds?.let { endsAt ->
                                        restoredTempShares += c.deviceId to endsAt
                                    }
                                }
                            }
                            validContacts.size
                        }
                        // Re-arm the expiry worker for every restored temp share: without it a
                        // restored share would stay on past its deadline until manually cleared.
                        restoredTempShares.forEach { (peerId, endsAtSec) ->
                            val delayMs = (endsAtSec * 1000L - restoreNowMs).coerceAtLeast(0L)
                            val request = OneTimeWorkRequestBuilder<TempShareExpiryWorker>()
                                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                                .setInputData(
                                    Data.Builder()
                                        .putString(TempShareExpiryWorker.INPUT_PEER_DEVICE_ID, peerId)
                                        .build()
                                )
                                .build()
                            workManager.enqueueUniqueWork(
                                TempShareExpiryWorker.workNameFor(peerId),
                                ExistingWorkPolicy.REPLACE,
                                request
                            )
                        }
                        restored += context.resources.getQuantityString(
                            com.locapeer.R.plurals.restore_contacts_count, contactCount, contactCount
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Contacts restore failed", e)
                        failed += context.getString(com.locapeer.R.string.backup_section_contacts)
                    }
                }
                if (BackupSection.GEOFENCES in sections && backup.geofences != null) {
                    try {
                        // Areas the engine can actually evaluate; assignments pointing at
                        // nothing (or at a malformed device id) are dropped instead of
                        // becoming inert rows that never fire.
                        val areas = backup.geofences.mapNotNull { BackupValidation.geofence(it) }
                        if (areas.size != backup.geofences.size) {
                            Log.w(TAG, "Skipped ${backup.geofences.size - areas.size} invalid geofence(s) in backup")
                        }
                        appDatabase.withTransaction {
                            areas.forEach { g ->
                                geofenceDao.upsert(
                                    GeofenceEntity(g.id, g.name, g.lat, g.lng, g.radiusMetres, polygon = g.polygon)
                                )
                            }
                            // Restore merges, so an assignment may target an area this device
                            // already had.
                            val knownFenceIds = geofenceDao.getAllIds().toHashSet()
                            val assignments = backup.geofenceAssignments.orEmpty()
                                .mapNotNull { BackupValidation.assignment(it, knownFenceIds) }
                            if (assignments.size != backup.geofenceAssignments.orEmpty().size) {
                                Log.w(TAG, "Skipped ${backup.geofenceAssignments.orEmpty().size - assignments.size} invalid geofence assignment(s) in backup")
                            }
                            assignments.forEach { a ->
                                geofenceAssignmentDao.upsert(
                                    com.locapeer.data.entity.GeofenceAssignmentEntity(
                                        id = a.id,
                                        geofenceId = a.geofenceId,
                                        trackedDeviceId = a.trackedDeviceId,
                                        triggerOn = a.triggerOn,
                                        active = a.active,
                                        scheduleRules = a.scheduleRules
                                    )
                                )
                            }
                            // Only for people who are contacts now: one added later must not
                            // start being told because of an old backup.
                            val knownPeerIds = peerDao.getAllPeers().first().mapTo(HashSet()) { it.deviceId }
                            geofenceAnnouncementDao.upsertAll(
                                backup.geofenceAnnouncements.orEmpty()
                                    .mapNotNull { BackupValidation.announcement(it, knownFenceIds, knownPeerIds) }
                            )
                        }
                        restored += context.resources.getQuantityString(
                            com.locapeer.R.plurals.restore_geofences_count, areas.size, areas.size
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Geofences restore failed", e)
                        failed += context.getString(com.locapeer.R.string.backup_section_geofences)
                    }
                }
                if (BackupSection.SETTINGS in sections && backup.settings != null) {
                    try {
                        val s = BackupValidation.settings(backup.settings)
                        // Same limits as the manual editor: a file must not set an over-long
                        // name, and a blank one must not wipe the profile name.
                        val restoredName = s.displayName.trim()
                            .take(com.locapeer.onboarding.MAX_OWN_DISPLAY_NAME_CHARS)
                        if (restoredName.isNotEmpty()) prefs.updateDisplayName(restoredName)
                        prefs.updateIntervals(s.stationaryIntervalMinutes, s.walkingIntervalMinutes,
                            s.runningIntervalMinutes, s.cyclingIntervalMinutes, s.drivingIntervalMinutes, s.lowBatteryIntervalMinutes)
                        prefs.setNavTabIds(s.navTabIds)
                        prefs.setStartRoute(s.startRoute)
                        prefs.setPinColor(s.pinColor)
                        prefs.setLocalLocationRetentionDays(s.localLocationRetentionDays)
                        prefs.setLocalMessageRetentionDays(s.localMessageRetentionDays)
                        prefs.setHistoryMinDistanceMeters(s.historyMinDistanceMeters)
                        prefs.setHistoryMaxAccuracyMeters(s.historyMaxAccuracyMeters)
                        prefs.setSendMaxAccuracyMeters(s.sendMaxAccuracyMeters)
                        // Refused while supervised or without the location permission: say so.
                        if (!applyHeartbeatEnabled(s.heartbeatEnabled)) {
                            failed += context.getString(com.locapeer.R.string.settings_share_location)
                        }
                        // Onboarding completion belongs to this installation, never to the backup.
                        prefs.setGlobalScheduleRules(s.globalScheduleRules)
                        prefs.setUseImperialSpeed(s.useImperialSpeed)
                        prefs.setUse24HourTime(s.use24HourTime)
                        prefs.setUseImperialElevation(s.useImperialElevation)
                        prefs.setUseImperialDistance(s.useImperialDistance)
                        prefs.setNotifyOnTrackingAlerts(s.notifyOnTrackingAlerts)
                        s.notifyWhenWatched?.let { prefs.setNotifyWhenWatched(it) }
                        prefs.setReverseGeocodingEnabled(s.reverseGeocodingEnabled)
                        // Newer fields are nullable: null means the backup predates the feature,
                        // so the local value is deliberately left untouched rather than reset.
                        s.themeMode?.let { mode ->
                            ThemeMode.entries.firstOrNull { it.name == mode }?.let { prefs.setThemeMode(it) }
                        }
                        s.useDynamicColor?.let { prefs.setUseDynamicColor(it) }
                        // Only a known colour id; anything else would silently read as DEFAULT.
                        s.bubbleColor?.let { id ->
                            com.locapeer.ui.theme.BubbleColor.entries.firstOrNull { it.id == id }
                                ?.let { prefs.setBubbleColor(it.id) }
                        }
                        s.appLockEnabled?.let { prefs.setAppLockEnabled(it) }
                        s.appLockTimeoutSeconds?.let { prefs.setAppLockTimeoutSeconds(it) }
                        s.mapStartingPoint?.let { prefs.setMapStartingPoint(it) }
                        // Numbers from the backup file are untrusted: an out-of-range zoom or point
                        // can make the map throw when it opens.
                        s.mapStartZoom?.takeIf { it.isFinite() }
                            ?.let { prefs.setMapStartZoom(it.coerceIn(MIN_RESTORED_ZOOM, MAX_RESTORED_ZOOM)) }
                        if (s.mapFixedLat != null || s.mapFixedLng != null) {
                            val lat = s.mapFixedLat ?: 0.0
                            val lng = s.mapFixedLng ?: 0.0
                            if (lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0) {
                                prefs.setMapFixedLocation(lat, lng)
                            }
                        }
                        s.showGeofencesOnMap?.let { prefs.setShowGeofencesOnMap(it) }
                        s.allowLiveBoost?.let { prefs.setAllowLiveBoost(it) }
                        s.liveUpdateIntervalSeconds?.let { prefs.setLiveUpdateIntervalSeconds(it) }
                        s.disabledRelayUrls?.let { prefs.setDisabledRelayUrls(it.toSet()) }
                        s.customRelays?.let { prefs.setCustomRelays(it) }
                        s.readReceiptsEnabled?.let { prefs.setReadReceiptsEnabled(it) }
                        s.typingIndicatorEnabled?.let { prefs.setTypingIndicatorEnabled(it) }
                        s.messageNotificationsEnabled?.let { prefs.setMessageNotificationsEnabled(it) }
                        s.alertNotificationsEnabled?.let { prefs.setAlertNotificationsEnabled(it) }
                        if (s.quietHoursEnabled != null || s.quietStartMinute != null || s.quietEndMinute != null) {
                            // Apply only what the file carries: a file with just the window must
                            // not switch quiet hours off, which is what the old `?: false` did.
                            prefs.setQuietHours(
                                enabled = s.quietHoursEnabled,
                                startMinute = s.quietStartMinute ?: -1,
                                endMinute = s.quietEndMinute ?: -1
                            )
                        }
                        // Reapply the in-app language (stored outside AppSettings). Skip when
                        // the backup predates this field so existing backups don't reset it.
                        s.appLanguageTag?.let { tag -> AppLanguage.apply(AppLanguage.fromTag(tag)) }
                        settingsRestored = true
                        restored += context.getString(com.locapeer.R.string.backup_section_settings)
                    } catch (e: Exception) {
                        Log.e(TAG, "Settings restore failed", e)
                        failed += context.getString(com.locapeer.R.string.backup_section_settings)
                    }
                }
                // Identity and/or display name may have changed; refresh the shown pubkey and QR.
                if (identityRestored || settingsRestored) {
                    refreshProfile()
                }
                _backupResult.value = BackupResult(
                    message = buildString {
                        if (restored.isNotEmpty()) {
                            append(context.getString(com.locapeer.R.string.restore_result_restored, restored.joinToString(", ")))
                        }
                        if (failed.isNotEmpty()) {
                            if (isNotEmpty()) append(". ")
                            append(context.getString(com.locapeer.R.string.restore_result_failed, failed.joinToString(", ")))
                        }
                        if (isEmpty()) append(context.getString(com.locapeer.R.string.restore_nothing))
                    },
                    isError = failed.isNotEmpty()
                )
            } catch (e: Exception) {
                // Defensive: per-section blocks already catch their own failures, so this only
                // trips on something unexpected. Still surface it and let finally clear the state.
                Log.e(TAG, "Restore failed unexpectedly", e)
                _backupResult.value = BackupResult(
                    context.getString(
                        com.locapeer.R.string.restore_failed,
                        context.getString(com.locapeer.R.string.scan_error_unknown)
                    ),
                    isError = true
                )
            } finally {
                _pendingRestore.value = null
                restoreInProgress.set(false)
            }
        }
    }

    fun dismissPendingRestore() {
        _pendingRestore.value = null
        _restorePasswordError.value = null
    }
    fun clearBackupResult() { _backupResult.value = null }

    /** True while the identity erase is in its final (irreversible) stage. The erase flow
     *  disables its own confirmation buttons once this flips, in case the process restart
     *  takes a moment on slow devices. */
    private val _erasingAllData = MutableStateFlow(false)
    val erasingAllData: StateFlow<Boolean> = _erasingAllData

    /**
     * "Delete identity & erase all data": stop the beacon, cancel pending background work,
     * close and delete the SQLCipher database, clear both preference stores, delete the
     * identity (and App Lock) Keystore entries and the database wrapping key, wipe caches,
     * then start a fresh process in onboarding. Contacts are not told - unlike "Leave
     * Contact", their devices keep this now abandoned identity - except a supervisor, who
     * gets a best-effort notice first.
     *
     * Deliberately fails forward: every step is idempotent on a next attempt or on the
     * regenerated-on-launch state, so any exception mid-way is logged and the process
     * restart still happens rather than leaving a half-wiped app no one can redo.
     */
    fun deleteIdentityAndEraseAllData() {
        if (_erasingAllData.value) return
        _erasingAllData.value = true
        // Must run to the end even if the user leaves the screen: cancelled midway, the
        // runCatching steps below swallowed the cancellation, so the database was deleted but
        // the identity key and settings were not, and the process still restarted as if done.
        launchToCompletion { withContext(Dispatchers.IO) {
            try {
                // 0. Best-effort in-band notice to the supervisor (kind 1066) that this
                //    identity is being erased, signed while the key still exists. This
                //    doesn't gate the wipe (erase must remain an unblockable escape and
                //    uninstall is out of the app's control anyway) - it just makes the
                //    silence that follows explainable instead of a mystery.
                //    Bounded, so a relay that never answers cannot stall the wipe: erase must
                //    stay an unblockable escape. The notice is queued while the key and the
                //    outbox database still exist.
                runCatching {
                    withTimeout(WIPE_NOTICE_TIMEOUT_MS) { supervisedModeManager.sendWipeNotice() }
                }.onFailure { Log.w(TAG, "Wipe notice not delivered", it) }

                // 1. Stop anything that would write after the deletions: the beacon service
                //    (its own SOS restore path reads files), WorkManager jobs, notifications.
                runCatching {
                    context.startService(Intent(context, HeartbeatService::class.java).apply { action = ACTION_STOP })
                }.onFailure { Log.w(TAG, "Could not stop heartbeat service during erase", it) }
                val _ = runCatching { workManager.cancelAllWork() }
                val _ = runCatching { (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancelAll() }

                // 2. Close Room first (deleting files behind open SQLCipher handles leaves
                //    wal-referenced removed pages), then delete the database and its key file
                //    plus the database wrap Keystore entry.
                val _ = runCatching { appDatabase.close() }
                val _ = runCatching { com.locapeer.data.DatabaseEncryption.eraseAll(context, com.locapeer.di.DatabaseModule.DB_NAME) }

                // 3. Identity: key DataStore + identity/AppLock Keystore entries.
                val _ = runCatching { keyManager.eraseAll() }

                // 4. Settings: name, intervals, schedules, mute lists, supervision state - the
                //    whole store. The key DataStore (step 3) holds the identity blob.
                val _ = runCatching { prefs.wipeAllSettings() }
                //    Per-contact proximity state (keyed by contact pubkeys) and the map's saved
                //    camera position live in their own stores, outside the settings store.
                val _ = runCatching { proximityStateStore.clearAll() }
                val _ = runCatching { com.locapeer.map.clearMapPrefs(context) }
                val _ = runCatching { com.locapeer.subscriber.SeenArrivals.clearAll(context) }
                val _ = runCatching { com.locapeer.subscriber.PeerQuietPeriods.clearAll(context) }
                val _ = runCatching { com.locapeer.subscriber.clearAllMissedHeartbeatAlertState(context) }
                val _ = runCatching { com.locapeer.peer.OutdatedContacts.clearAll(context) }

                // 5. Derived caches: decrypted media, recorded send audio, and the map tiles
                //    (tiles map visited locations out of the device just like history would).
                val _ = runCatching { context.cacheDir?.deleteRecursively() }
                val _ = runCatching { com.locapeer.map.deleteMapTileCache(context) }
                //    The app language is kept outside the settings store. Late, since changing it
                //    can recreate the open screen.
                val _ = runCatching { com.locapeer.util.AppLocale.eraseStored(context) }

                // 6. Relaunch into onboarding and kill this process: Hilt singletons, service
                //    connections and DataStore instances were built around the erased state,
                //    so no runtime code should observe it.
                context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    val _ = runCatching { context.startActivity(intent) }
                }
                Runtime.getRuntime().exit(0)
            } catch (e: Exception) {
                Log.e(TAG, "Identity erase failed; restarting into a fresh process anyway", e)
                Runtime.getRuntime().exit(0)
            }
        } }
    }

    private val _backupResult = MutableStateFlow<BackupResult?>(null)
    val backupResult: StateFlow<BackupResult?> = _backupResult

    private val _pendingRestore = MutableStateFlow<PendingRestore?>(null)
    val pendingRestore: StateFlow<PendingRestore?> = _pendingRestore

    fun enableSupervisedMode(supervisorPubkey: String) {
        // Runs to completion: stopped after the first write, the device would wait for a
        // supervisor who was never asked and never gets its location.
        launchToCompletion {
            prefs.setSupervisedMode(enabled = true, supervisorPubkey = supervisorPubkey)
            // Supervision only works if the supervisor receives this device's location, so
            // promote the supervisor contact's role to also send (NONE -> SEND,
            // RECEIVE -> SEND_RECEIVE), leaving any existing RECEIVE capability intact.
            // Without this the beacon never targets the supervisor (it only sends to
            // SEND/SEND_RECEIVE peers) and the supervised device shows no pin on their side.
            val supervisor = peerDao.getPeer(supervisorPubkey)
            if (supervisor != null) {
                val promotedRole = PeerEntity.roleWithSend(supervisor.locationRole)
                if (promotedRole != supervisor.locationRole) {
                    peerDao.upsertPeer(supervisor.copy(locationRole = promotedRole))
                }
            }
            supervisedModeManager.sendRegisterRequest(supervisorPubkey)
        }
    }

    /** Turning supervised mode off mirrors the registration handshake while supervision
     *  is active: the device asks (kind 1064) and the supervisor answers (kind 1065;
     *  approval clears the mode, denial keeps the gate). Only a pending (never-accepted)
     *  request is still cancellable locally - nothing was in force yet. */
    fun disableSupervisedMode() {
        viewModelScope.launch {
            if (prefs.settings.first().supervisionActive) {
                supervisedModeManager.requestDisable()
            } else {
                prefs.clearSupervisedMode()
                supervisedModeManager.reset()
            }
        }
    }

    fun cancelDisableRequest() = supervisedModeManager.cancelDisableRequest()

    /** Returns the id of the request the gate that asked must wait for. */
    fun requestSettingsUnlock(): String = supervisedModeManager.requestAccess()

    fun resetUnlockState() = supervisedModeManager.resetUnlock()

    fun updateIntervals(
        stationary: Int? = null,
        walking: Int? = null,
        running: Int? = null,
        cycling: Int? = null,
        driving: Int? = null,
        lowBattery: Int? = null
    ) {
        viewModelScope.launch {
            prefs.updateIntervals(stationary, walking, running, cycling, driving, lowBattery)
        }
    }

    fun resetIntervals() {
        viewModelScope.launch { prefs.resetIntervals() }
    }

    fun setStartRoute(route: String) {
        viewModelScope.launch { prefs.setStartRoute(route) }
    }

    fun setLocalLocationRetentionDays(days: Int) {
        viewModelScope.launch { prefs.setLocalLocationRetentionDays(days) }
    }

    fun setLocalMessageRetentionDays(days: Int) {
        viewModelScope.launch { prefs.setLocalMessageRetentionDays(days) }
    }

    fun setSendMaxAccuracyMeters(meters: Int) {
        viewModelScope.launch { prefs.setSendMaxAccuracyMeters(meters) }
    }

    fun setUnitSystem(system: UnitSystem) {
        viewModelScope.launch { prefs.setUnitSystem(system) }
    }

    fun setUse24HourTime(use24Hour: Boolean) {
        viewModelScope.launch { prefs.setUse24HourTime(use24Hour) }
    }

    fun setNotifyWhenWatched(notify: Boolean) {
        viewModelScope.launch { prefs.setNotifyWhenWatched(notify) }
    }

    fun setNotifyOnTrackingAlerts(notify: Boolean) {
        viewModelScope.launch { prefs.setNotifyOnTrackingAlerts(notify) }
    }

    fun setAllowLiveBoost(enabled: Boolean) {
        viewModelScope.launch { prefs.setAllowLiveBoost(enabled) }
    }

    fun setLiveUpdateIntervalSeconds(seconds: Int) {
        viewModelScope.launch { prefs.setLiveUpdateIntervalSeconds(seconds) }
    }

    fun setReverseGeocodingEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setReverseGeocodingEnabled(enabled) }
    }

    fun setReadReceiptsEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setReadReceiptsEnabled(enabled) }
    }

    fun setTypingIndicatorEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setTypingIndicatorEnabled(enabled) }
    }

    fun setMessageNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setMessageNotificationsEnabled(enabled) }
    }

    fun setAlertNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setAlertNotificationsEnabled(enabled) }
    }

    fun setQuietHoursEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setQuietHours(enabled) }
    }

    fun setQuietHoursWindow(startMinute: Int, endMinute: Int) {
        viewModelScope.launch {
            prefs.setQuietWindow(startMinute, endMinute)
        }
    }

    fun setAppLockEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.setAppLockEnabled(enabled) }
    }

    fun setAppLockTimeoutSeconds(seconds: Int) {
        viewModelScope.launch { prefs.setAppLockTimeoutSeconds(seconds) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { prefs.setThemeMode(mode) }
    }

    fun setUseDynamicColor(use: Boolean) {
        viewModelScope.launch { prefs.setUseDynamicColor(use) }
    }

    fun setBubbleColor(id: String) {
        viewModelScope.launch { prefs.setBubbleColor(id) }
    }

    fun stopTemporaryShare(peerDeviceId: String) {
        launchToCompletion {
            sharingConfigDao.setTemporaryShareEndsAt(peerDeviceId, null)
            // Match PeerSharingViewModel.clearTemporaryShare: drop the pending expiry worker
            // too. The worker's clear is already idempotent, so this only keeps the pending
            // job list tidy - never a correctness issue.
            workManager.cancelUniqueWork(TempShareExpiryWorker.workNameFor(peerDeviceId))
            changeReporter.report(
                com.locapeer.supervised.SupervisionChangeReporter.Areas.TEMP_SHARE_END,
                peerDao.getPeer(peerDeviceId)?.displayName
            )
        }
    }

    companion object {
        private val jsonExport = Json { encodeDefaults = true }
        private val jsonImport = Json { ignoreUnknownKeys = true }
        private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024
        /** Highest backup format this build understands; newer files are refused, not truncated. */
        private const val BACKUP_VERSION = 3
        /** A restorable identity is a 32-byte secp256k1 scalar written as 64 lowercase hex chars. */
        private val PRIVATE_KEY_REGEX = Regex("^[0-9a-f]{64}$")
        /** Nostr pubkeys are serialised as 64 lowercase hex chars. */
        private val PUBKEY_REGEX = Regex("^[0-9a-f]{64}$")

        private fun sectionLabelRes(section: BackupSection): Int = when (section) {
            BackupSection.PRIVATE_KEY -> com.locapeer.R.string.backup_section_private_key
            BackupSection.CONTACTS -> com.locapeer.R.string.backup_section_contacts
            BackupSection.GEOFENCES -> com.locapeer.R.string.backup_section_geofences
            BackupSection.SETTINGS -> com.locapeer.R.string.backup_section_settings
        }
    }

}

// Bounds for a map start zoom read from a backup (the map's own range).
private const val MIN_RESTORED_ZOOM = 1.0
private const val MAX_RESTORED_ZOOM = 19.0

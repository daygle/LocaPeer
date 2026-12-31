package com.locapeer.map

import android.content.Context
import android.util.Log
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.sos.SosManager
import com.locapeer.subscriber.SosEnds
import com.locapeer.subscriber.withSosEnds
import com.locapeer.subscriber.overdueAfterMs
import com.locapeer.util.GeoMath
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.maplibre.android.geometry.LatLng
import java.io.IOException
import javax.inject.Inject

// A damaged file only loses the saved camera position, so it is replaced instead of failing every read.
internal const val MAP_STORE = "map_prefs"
private val Context.mapPrefs by preferencesDataStore(
    name = MAP_STORE,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** Drops the map's saved camera position. */
internal suspend fun clearMapPrefs(context: Context) {
    context.applicationContext.mapPrefs.edit { it.clear() }
}

/** MapLibre's tile cache. It lives in the files directory, not the cache directory. */
private const val MAP_TILE_DATABASE = "mbgl-offline.db"

/**
 * Deletes the map tiles cached on disk, which show the places the user has looked at. MapLibre may
 * still have the database open, so this is only for the erase, which ends the process right after.
 */
internal fun deleteMapTileCache(context: Context) {
    val directory = context.filesDir
    val files = directory.listFiles { file -> file.name.startsWith(MAP_TILE_DATABASE) }
    check(files != null || !directory.exists()) { "Could not list the map tile cache" }
    val remaining = files.orEmpty().filter { file -> file.exists() && (!file.delete() || file.exists()) }
    check(remaining.isEmpty()) {
        "Could not delete map tile cache: ${remaining.joinToString { it.name }}"
    }
}

/** Whether a fixed start point was chosen; unset, both are 0. One alone is the equator or the prime meridian. */
internal fun isMapPointSet(lat: Double, lng: Double): Boolean = lat != 0.0 || lng != 0.0

data class PinData(
    val peer: PeerEntity,
    val heartbeat: HeartbeatEntity?,
    val isOverdue: Boolean,
    /**
     * True when this contact is currently broadcasting at the fast live-view cadence
     * *and* their most recent fix is fresh - i.e. they are streaming their location live
     * right now (because someone is watching them). Inferred from the gap between the
     * heartbeats we receive; see [LivePinDetector].
     */
    val isLive: Boolean = false,
    /**
     * True while this contact has our pin selected on *their* map - i.e. they hold a
     * live-view lease on this device (see [com.locapeer.beacon.LiveViewRegistry]), which is
     * what speeds up our own broadcasts. Shown as an eye badge on their pin.
     */
    val isWatchingMe: Boolean = false
)

data class GeofenceOnMap(
    val fence: GeofenceEntity,
    /** Names of the contacts this shared geofence is assigned to (or "Unassigned"). */
    val assignedLabel: String
)

data class MapUiState(
    val pins: List<PinData> = emptyList(),
    val geofences: List<GeofenceOnMap> = emptyList()
)

/** How long an SOS keeps the pin of a contact whose location isn't otherwise received. */
private const val SOS_PIN_MS = 24 * 60 * 60_000L

/** Contacts we receive locations from are on the map, and anyone who has just raised an SOS. */
internal fun hasMapPin(peer: PeerEntity, latest: HeartbeatEntity?, nowMs: Long): Boolean =
    peer.locationRole == PeerEntity.ROLE_RECEIVE || peer.locationRole == PeerEntity.ROLE_SEND_RECEIVE ||
        (latest != null && latest.isSos && nowMs - latest.receivedAt < SOS_PIN_MS)

// Holds the latest raw data from the five DB/key flows so the ticker can combine
// with it without nesting six incompatible types in a single combine call.
private data class UiSnapshot(
    val peers: List<PeerEntity>,
    val heartbeats: List<HeartbeatEntity>,
    val fences: List<GeofenceEntity>,
    val assignments: List<com.locapeer.data.entity.GeofenceAssignmentEntity>,
    val myPubkey: String?
)

/** The user's settings the map screen draws with. */
data class MapSettings(
    val myDisplayName: String,
    val myPinColor: String,
    val myPinEmoji: String,
    val startZoom: Double,
    val startingPoint: String,
    val fixedLat: Double,
    val fixedLng: Double,
    val showGeofences: Boolean,
    val canRotate: Boolean,
    /** Null follows the phone's light or dark setting. */
    val dark: Boolean?,
    val tilted: Boolean,
    /**
     * Look up street addresses for tapped pins via the device geocoder. Off by default:
     * like the History report, this sends the queried coordinates to the OS geocoding
     * backend, so it stays behind the same explicit opt-in.
     */
    val reverseGeocodingEnabled: Boolean,
    /** Whether location sharing is on; false until the settings are read. */
    val sharingOn: Boolean,
)

@HiltViewModel
class MapViewModel @Inject constructor(
    private val peerDao: PeerDao,
    private val heartbeatDao: HeartbeatDao,
    private val geofenceDao: GeofenceDao,
    private val geofenceAssignmentDao: com.locapeer.data.dao.GeofenceAssignmentDao,
    proximityAlertDao: com.locapeer.data.dao.ProximityAlertDao,
    geofenceAnnouncementDao: com.locapeer.data.dao.GeofenceAnnouncementDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val sosManager: SosManager,
    sosTroubles: com.locapeer.sos.SosTroubles,
    private val liveViewSender: com.locapeer.beacon.LiveViewSender,
    private val liveViewRegistry: com.locapeer.beacon.LiveViewRegistry,
    private val keyManager: KeyManager,
    private val relayClient: NostrRelayClient,
    private val appPreferences: AppPreferences,
    @ApplicationContext private val appContext: Context,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {

    val relayStatus = relayClient.relayStatus

    val mapSettings: StateFlow<MapSettings> = appPreferences.settings
        .map { it.toMapSettings() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Lazily, AppSettings(heartbeatEnabled = false).toMapSettings())

    private fun AppSettings.toMapSettings() = MapSettings(
        myDisplayName = displayName.ifBlank { appContext.getString(com.locapeer.R.string.fallback_me) },
        myPinColor = pinColor,
        myPinEmoji = pinEmoji,
        startZoom = mapStartZoom,
        startingPoint = mapStartingPoint,
        fixedLat = mapFixedLat,
        fixedLng = mapFixedLng,
        showGeofences = showGeofencesOnMap,
        canRotate = mapRotationEnabled,
        dark = mapDark,
        tilted = mapTilted,
        reverseGeocodingEnabled = reverseGeocodingEnabled,
        sharingOn = canShareRoutineLocation,
    )

    /** Alerts about contacts are on while location sharing is known to be off (see [MapWarning.ALERTS_NEED_SHARING]). */
    val alertsWithoutSharing: StateFlow<Boolean> = combine(
        appPreferences.settings.map { it.canShareRoutineLocation }.distinctUntilChanged(),
        geofenceAssignmentDao.observeAll().map { all -> all.any { it.active } },
        proximityAlertDao.getAll().map { all -> all.any { it.active } },
    ) { sharing, geofences, proximity -> !sharing && (geofences || proximity) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Choosing what the phone uses anyway goes back to following the phone. */
    fun setMapDark(dark: Boolean, systemDark: Boolean) {
        viewModelScope.launch { appPreferences.setMapDark(dark.takeIf { it != systemDark }) }
    }

    fun setMapTilted(tilted: Boolean) {
        viewModelScope.launch { appPreferences.setMapTilted(tilted) }
    }

    fun toggleGeofences() {
        viewModelScope.launch {
            appPreferences.setShowGeofencesOnMap(!mapSettings.value.showGeofences)
        }
    }

    // The contact (pubkey) this screen is currently asking for live updates, or null. Lets
    // the screen's effects call start/stop idempotently; only genuine changes reach the
    // shared sender.
    private var liveTarget: String? = null

    /** Ask [targetPubkey] - the contact whose pin is selected - to broadcast live. */
    fun startLiveView(targetPubkey: String) {
        if (liveTarget == targetPubkey) return
        liveTarget = targetPubkey
        liveViewSender.startViewing(owner = this, targetPubkey = targetPubkey)
    }

    /** True when the selected contact's live session reached its time limit. */
    val liveSessionEnded: StateFlow<Boolean> = liveViewSender.sessionEnded

    /** Start a new live session for the selected contact after the last one ended. */
    fun resumeLiveView() {
        if (liveTarget != null) liveViewSender.resumeViewing()
    }

    /** Stop asking anyone for live updates from this screen, if currently doing so. */
    fun stopLiveView() {
        if (liveTarget == null) return
        liveTarget = null
        liveViewSender.stopViewing(owner = this)
    }

    override fun onCleared() {
        // The screen normally stops us via onDispose, but a process-level teardown may
        // clear the ViewModel without it; make sure the announce loop can't outlive us.
        stopLiveView()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val userLocation: StateFlow<LatLng?> = keyManager.publicKeyHexFlow
        .flatMapLatest { myPubkey ->
            if (myPubkey == null) flowOf(null)
            else heartbeatDao.observeLatestHeartbeat(myPubkey).map { hb ->
                hb?.let { LatLng(it.lat, it.lng) }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _lastMapCenter = MutableStateFlow<Triple<Double, Double, Double>?>(null)
    val lastMapCenter: StateFlow<Triple<Double, Double, Double>?> = _lastMapCenter.asStateFlow()

    // Seed synchronously from the nav args so an explicit "show on map" target is already
    // visible on the screen's first composition, before the async collectors below run.
    // Otherwise the map's own start-up centering can win the race and jump to the user's
    // location instead of the requested contact location.
    private val _centerOnArgs = MutableStateFlow<LatLng?>(
        coordinateArgs(savedStateHandle.get<String>("lat"), savedStateHandle.get<String>("lng"))
            ?.let { (lat, lng) -> LatLng(lat, lng) }
    )
    val centerOnArgs: StateFlow<LatLng?> = _centerOnArgs.asStateFlow()
    val navPeerId: StateFlow<String?> = savedStateHandle.getStateFlow("peerId", null)

    val isSosActive: StateFlow<Boolean> = sosManager.isSosActive
    val isSosStarting: StateFlow<Boolean> = sosManager.isSosStarting

    val hasSosContacts: StateFlow<Boolean> = sharingConfigDao.observeAll()
        .map { configs -> configs.any { it.isSosContact } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    init {
        viewModelScope.launch {
            try {
                keyManager.ensureKeypair()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A transient Keystore failure must not crash the map; callers retry on demand.
                android.util.Log.w("MapViewModel", "Could not prepare identity key", e)
            }
        }
        // Observe navigation arguments. We use flows because if the user is already on the map
        // and taps a "show on map" button elsewhere, the same ViewModel instance may be
        // reused (due to launchSingleTop), and SavedStateHandle will be updated with new args.
        viewModelScope.launch {
            combine(
                savedStateHandle.getStateFlow<String?>("lat", null),
                savedStateHandle.getStateFlow<String?>("lng", null),
                savedStateHandle.getStateFlow<String?>("peerId", null)
            ) { lat, lng, peerId -> Triple(lat, lng, peerId) }
                .collect { (latStr, lngStr, peerId) ->
                    val coordinates = coordinateArgs(latStr, lngStr)
                    if (coordinates != null) {
                        _centerOnArgs.value = LatLng(coordinates.first, coordinates.second)
                    } else if (peerId != null) {
                        heartbeatDao.getLatestHeartbeat(peerId)?.let { hb ->
                            _centerOnArgs.value = LatLng(hb.lat, hb.lng)
                        }
                    }
                }
        }

        viewModelScope.launch {
            val prefs = try {
                appContext.mapPrefs.data.first()
            } catch (e: IOException) {
                Log.w("MapViewModel", "Could not read the saved map position", e)
                emptyPreferences()
            }
            val lat = prefs[KEY_LAT]
            val lng = prefs[KEY_LNG]
            val zoom = prefs[KEY_ZOOM]

            val args = coordinateArgs(savedStateHandle.get<String>("lat"), savedStateHandle.get<String>("lng"))

            if (args != null) {
                _lastMapCenter.value = Triple(args.first, args.second, 16.0)
            } else if (lat != null && lng != null && zoom != null) {
                // If we have center args, we'll use those instead of saved center for the initial view
                if (_centerOnArgs.value == null) {
                    _lastMapCenter.value = Triple(lat, lng, zoom)
                }
            }
        }
    }

    /** Parses the map's lat/lng nav args, rejecting anything MapLibre's `LatLng` would throw on
     *  (NaN, infinities, out-of-range values) - these can originate in peer-sent location links. */
    private fun coordinateArgs(lat: String?, lng: String?): Pair<Double, Double>? {
        val latValue = lat?.toDoubleOrNull() ?: return null
        val lngValue = lng?.toDoubleOrNull() ?: return null
        return if (GeoMath.isValidCoordinate(latValue, lngValue)) latValue to lngValue else null
    }

    fun consumeCenterArgs() {
        _centerOnArgs.value = null
        // Clear the args from SavedStateHandle so they don't re-trigger on config change
        savedStateHandle["lat"] = null
        savedStateHandle["lng"] = null
        savedStateHandle["peerId"] = null
    }

    fun saveMapPosition(lat: Double, lng: Double, zoom: Double) {
        viewModelScope.launch {
            try {
                appContext.mapPrefs.edit { prefs ->
                    prefs[KEY_LAT] = lat
                    prefs[KEY_LNG] = lng
                    prefs[KEY_ZOOM] = zoom
                }
            } catch (e: IOException) {
                Log.w("MapViewModel", "Could not save the map position", e)
            }
        }
    }

    fun activateSos(): Boolean = sosManager.activateSos()

    fun deactivateSos() = sosManager.deactivateSos()

    fun onSosPermissionRefused() = sosManager.onPermissionRefused()

    fun dropFailedSos() = sosManager.dropFailedStart()

    internal val sosTrouble: StateFlow<com.locapeer.sos.SosTrouble?> =
        sosTroubles.current.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Emits [Unit] once per minute so [uiState] re-evaluates overdue flags even when
     * no new heartbeats arrive (the DB-backed flows only emit on row changes).
     */
    private val tickerFlow: Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(60_000L)
        }
    }

    private val snapshotFlow = combine(
        peerDao.getAllPeers(),
        heartbeatDao.getLatestHeartbeatPerDevice().combine(SosEnds.observe(appContext)) { latest, ends ->
            latest.withSosEnds(ends)
        },
        geofenceDao.getAllGeofences(),
        geofenceAssignmentDao.observeAll(),
        // Cached public-key flow instead of ensureKeypair() so a new heartbeat doesn't
        // trigger an Android Keystore decrypt on every emission just to filter own pin.
        keyManager.publicKeyHexFlow
    ) { peers, heartbeats, fences, assignments, myPubkey ->
        UiSnapshot(peers, heartbeats, fences, assignments, myPubkey)
    }.distinctUntilChanged()
        // Shared: [geofencesFlow] and [uiState] both read it, and each change would otherwise run
        // all of these queries twice. Nothing is replayed once unused, so no stale map comes back.
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), replay = 1)

    private val geofencesFlow = combine(
        snapshotFlow, geofenceAnnouncementDao.observeAll(), peerDao.getAllPeers()
    ) { snapshot, announcements, allPeers ->
        val toldByFence = announcements.groupBy { it.geofenceId }
        val nameByDevice = allPeers.filter { it.displayName.isNotBlank() }.associate { it.deviceId to it.displayName }
        val assignmentsByFence = snapshot.assignments.groupBy { it.geofenceId }
        val unknownLabel = appContext.getString(com.locapeer.R.string.geo_unknown)
        val unassignedLabel = appContext.getString(com.locapeer.R.string.geo_unassigned)
        snapshot.fences.map { fence ->
            val names = assignmentsByFence[fence.id].orEmpty()
                .map { nameByDevice[it.trackedDeviceId] ?: unknownLabel }
                .distinct()
            val told = toldByFence[fence.id].orEmpty().map { nameByDevice[it.recipientDeviceId] ?: unknownLabel }
            GeofenceOnMap(
                fence,
                when {
                    names.isNotEmpty() -> names.joinToString(", ")
                    // Not watching anyone, but in use to tell others about this user.
                    told.isNotEmpty() ->
                        appContext.getString(com.locapeer.R.string.geo_tells_label, told.joinToString(", "))
                    else -> unassignedLabel
                }
            )
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // deviceId -> (previous, latest) heartbeat seen by [uiState], so the Live badge can be
    // inferred from the gap between consecutive heartbeats (see [LivePinDetector]). Only
    // touched from the sequential uiState combine transform.
    private val recentHeartbeats = HashMap<String, Pair<HeartbeatEntity?, HeartbeatEntity>>()

    /** Pubkeys of the contacts currently watching us live (see [LiveViewRegistry.viewersFlow]). */
    private val watchersFlow: StateFlow<Set<String>> = liveViewRegistry.viewersFlow()
        // Drives the eye badges (watchers' pins and our own dot). Event-driven: it only
        // re-reads the leases while someone is watching, never while nobody is.
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * Names of every contact watching us live right now, shown when the user taps their
     * own (eye-badged) location dot. Resolved against *all* contacts, not just those with a
     * pin on our map, so a contact who receives our location without sharing theirs counts.
     */
    val watcherNames: StateFlow<List<String>> = combine(watchersFlow, peerDao.getAllPeers()) { watchers, peers ->
        if (watchers.isEmpty()) emptyList()
        else peers
            .filter { it.deviceId in watchers || it.publicKeyHex in watchers }
            .map { it.displayName.ifBlank { appContext.getString(com.locapeer.R.string.geo_unknown) } }
            .sorted()
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Bumped when the earliest Live badge is due to expire, so [uiState] turns it off on
    // time. Scheduled only while some pin is live - no polling otherwise (the minute
    // ticker alone would leave a badge up for up to a minute after the stream stops).
    private val liveExpiryTick = MutableStateFlow(0L)
    private var liveExpiryJob: kotlinx.coroutines.Job? = null

    private fun scheduleLiveExpiry(atMs: Long?) {
        liveExpiryJob?.cancel()
        if (atMs == null) return
        liveExpiryJob = viewModelScope.launch {
            delay((atMs - System.currentTimeMillis()).coerceAtLeast(0L) + 50L)
            liveExpiryTick.value++
        }
    }

    val uiState: StateFlow<MapUiState> = combine(
        snapshotFlow,
        geofencesFlow,
        tickerFlow,
        watchersFlow,
        liveExpiryTick
    ) { snapshot, fences, _, watchers, _ ->
        var nextLiveExpiry: Long? = null
        val heartbeatMap = snapshot.heartbeats.associateBy { it.deviceId }
        val now = System.currentTimeMillis()
        val pins = snapshot.peers.filter {
            it.deviceId != snapshot.myPubkey && hasMapPin(it, heartbeatMap[it.deviceId], now)
        }.map { peer ->
            val hb = heartbeatMap[peer.deviceId]
            // Use receivedAt (stamped by the receiver's own clock at insertion) rather than
            // timestamp (the sender's device clock) to avoid false overdue flags caused by
            // inter-device clock skew.
            val overdue = hb != null && (now - hb.receivedAt) > overdueAfterMs(hb.expectedIntervalSeconds, hb.isSos)
            // Live = broadcasting at the fast live-view floor with a genuinely fresh fix.
            // The freshness window (a few live intervals) keeps the badge from lingering
            // once their re-sends stop, well before the much later overdue threshold.
            val previous = hb?.let { latest ->
                val seen = recentHeartbeats[peer.deviceId]
                when {
                    seen == null -> {
                        recentHeartbeats[peer.deviceId] = null to latest
                        null
                    }
                    seen.second.id == latest.id -> seen.first
                    else -> seen.second.also { recentHeartbeats[peer.deviceId] = it to latest }
                }
            }
            val liveUntil = LivePinDetector.liveUntil(previous, hb)
            val live = !overdue && liveUntil != null && now < liveUntil
            if (live) nextLiveExpiry = minOf(nextLiveExpiry ?: liveUntil, liveUntil)
            val watchingMe = peer.deviceId in watchers || peer.publicKeyHex in watchers
            PinData(peer, hb, overdue, live, watchingMe)
        }
        // Drop contacts that no longer have a pin, so a removed and re-added contact cannot
        // inherit a pre-removal (previous, latest) pair as its Live-badge baseline.
        recentHeartbeats.keys.retainAll(heartbeatMap.keys)
        scheduleLiveExpiry(nextLiveExpiry)
        MapUiState(pins = pins, geofences = fences)
        // WhileSubscribed, not Lazily: once started, a Lazily flow keeps the minute ticker
        // running and re-runs the latest-heartbeat query on every incoming heartbeat (every
        // few seconds while a contact streams live) for as long as the ViewModel lives -
        // including while the app sits in the background with nothing on screen.
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MapUiState())

    companion object {
        private val KEY_LAT = doublePreferencesKey("map_last_lat")
        private val KEY_LNG = doublePreferencesKey("map_last_lng")
        private val KEY_ZOOM = doublePreferencesKey("map_last_zoom")
    }

    fun formatTimestamp(millis: Long, nowMs: Long): String =
        com.locapeer.util.DisplayFormat.relativeTimestamp(millis, nowMs)
}

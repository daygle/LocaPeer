package com.locapeer.geofence

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.data.dao.AssignmentWithArea
import com.locapeer.data.dao.GeofenceAnnouncementDao
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.GeofenceAssignmentEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.locapeer.util.launchToCompletion
import java.util.UUID
import javax.inject.Inject

data class BroadcasterWithLocation(
    val peer: PeerEntity,
    val lastHeartbeat: HeartbeatEntity?
)

@HiltViewModel
class GeofenceViewModel @Inject constructor(
    private val geofenceDao: GeofenceDao,
    private val assignmentDao: GeofenceAssignmentDao,
    private val announcementDao: GeofenceAnnouncementDao,
    private val peerDao: PeerDao,
    private val heartbeatDao: HeartbeatDao,
    appPreferences: AppPreferences
) : ViewModel() {

    /**
     * Address search in the geofence editor queries the OS geocoder, so it stays behind
     * the same "Look Up Addresses" opt-in as reverse geocoding in History and on map pins.
     */
    val addressSearchEnabled = appPreferences.settings
        .map { it.reverseGeocodingEnabled }
        .stateIn(viewModelScope, SharingStarted.Lazily, false)

    /** Shared geofence areas (location + radius), independent of any contact. */
    val geofences = geofenceDao.getAllGeofences()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Every assignment across all contacts - used to show which contacts an area is assigned to. */
    val allAssignments = assignmentDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Who is told when this user arrives at or leaves each area. */
    val announcements = announcementDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Every contact: anyone can be told about an arrival, whatever the location sharing role. */
    val allContacts = peerDao.getAllPeers()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val receiveContacts = peerDao.getReceiveContacts()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val receiveContactsWithLocation = combine(
        peerDao.getReceiveContacts(),
        heartbeatDao.getLatestHeartbeatPerDevice()
    ) { peers, heartbeats ->
        val hbMap = heartbeats.associateBy { it.deviceId }
        peers.map { peer -> BroadcasterWithLocation(peer, hbMap[peer.deviceId]) }
        // Stop re-querying on every incoming heartbeat once the screen is off-screen.
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Assignments (area + trigger) that watch a single tracked contact. */
    fun assignmentsForContact(deviceId: String): Flow<List<AssignmentWithArea>> =
        assignmentDao.observeAssignmentsForContact(deviceId)

    // --- Geofence areas ---
    // Writes run to completion: an import queues one create per area and the user may leave
    // right after, and deleting an area is two steps that must not stop halfway.

    fun createArea(name: String, lat: Double, lng: Double, radiusMetres: Int, polygon: String? = null) {
        launchToCompletion {
            geofenceDao.upsert(
                GeofenceEntity(
                    id = UUID.randomUUID().toString(),
                    name = capAreaName(name),
                    lat = lat,
                    lng = lng,
                    radiusMetres = radiusMetres,
                    polygon = polygon
                )
            )
        }
    }

    fun updateArea(area: GeofenceEntity) {
        launchToCompletion { geofenceDao.upsert(area.copy(name = capAreaName(area.name))) }
    }

    fun deleteArea(area: GeofenceEntity) {
        launchToCompletion {
            assignmentDao.deleteForGeofence(area.id)
            announcementDao.deleteForGeofence(area.id)
            geofenceDao.delete(area)
        }
    }

    // --- Telling contacts about this user ---

    /** Sets who is told about [geofenceId]; no recipients turns it off. */
    fun setAnnouncements(geofenceId: String, recipients: Set<String>, triggerOn: String, scheduleRules: String) {
        launchToCompletion {
            announcementDao.replaceForGeofence(
                geofenceId,
                recipients.map { GeofenceAnnouncementEntity(geofenceId, it, triggerOn, scheduleRules) }
            )
        }
    }

    // --- Contact assignments ---

    fun addAssignment(geofenceId: String, trackedDeviceId: String, triggerOn: String, scheduleRules: String = "[]") {
        launchToCompletion {
            assignmentDao.upsert(
                GeofenceAssignmentEntity(
                    id = UUID.randomUUID().toString(),
                    geofenceId = geofenceId,
                    trackedDeviceId = trackedDeviceId,
                    triggerOn = triggerOn,
                    scheduleRules = scheduleRules
                )
            )
        }
    }

    fun updateAssignment(
        existing: AssignmentWithArea,
        trackedDeviceId: String,
        geofenceId: String,
        triggerOn: String,
        scheduleRules: String
    ) {
        launchToCompletion {
            assignmentDao.upsert(
                GeofenceAssignmentEntity(
                    id = existing.assignmentId,
                    geofenceId = geofenceId,
                    trackedDeviceId = trackedDeviceId,
                    triggerOn = triggerOn,
                    active = existing.active,
                    scheduleRules = scheduleRules,
                    // Editing an assignment must not reset its creation time.
                    createdAt = existing.createdAt
                )
            )
        }
    }

    fun setAssignmentActive(assignmentId: String, active: Boolean) {
        launchToCompletion { assignmentDao.setActive(assignmentId, active) }
    }

    fun removeAssignment(assignmentId: String) {
        launchToCompletion { assignmentDao.deleteById(assignmentId) }
    }
}

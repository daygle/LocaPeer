package com.locapeer.geofence

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.data.dao.AssignmentWithArea
import com.locapeer.data.dao.GeofenceAnnouncementDao
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.GeofenceAssignmentEntity
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.locapeer.util.launchToCompletion
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class GeofenceViewModel @Inject constructor(
    private val geofenceDao: GeofenceDao,
    private val assignmentDao: GeofenceAssignmentDao,
    private val announcementDao: GeofenceAnnouncementDao,
    private val peerDao: PeerDao,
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

    /** Assignments (area + trigger) that watch a single tracked contact. */
    fun assignmentsForContact(deviceId: String): Flow<List<AssignmentWithArea>> =
        assignmentDao.observeAssignmentsForContact(deviceId)

    // --- Geofence areas ---
    // Writes run to completion: the user may leave right after starting one.

    fun createArea(name: String, lat: Double, lng: Double, radiusMetres: Int, polygon: String?, color: GeofenceColor) {
        launchToCompletion { geofenceDao.upsert(newArea(name, lat, lng, radiusMetres, polygon, color)) }
    }

    /**
     * Adds the areas that aren't here yet, so importing a file twice doesn't double them. [onResult]
     * gets the number added, or null when they could not be saved.
     */
    internal fun importAreas(areas: List<GeofenceExchange.ImportedArea>, onResult: (Int?) -> Unit) {
        launchToCompletion {
            val added = try {
                val known = geofenceDao.getAllGeofences().first().mapTo(HashSet(), ::sameAreaKey)
                val new = areas.map { newArea(it.name, it.lat, it.lng, it.radiusMetres, it.polygon, it.color) }
                    .filter { known.add(sameAreaKey(it)) }
                geofenceDao.upsertAll(new)
                new.size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("GeofenceViewModel", "Could not save imported areas", e)
                null
            }
            onResult(added)
        }
    }

    /** Equal for two areas with the same name and outline. A polygon's centre and radius follow from its ring. */
    private fun sameAreaKey(area: GeofenceEntity): Any =
        area.name to (area.polygon ?: AreaShape(area.lat, area.lng, area.radiusMetres, polygon = null))

    private fun newArea(name: String, lat: Double, lng: Double, radiusMetres: Int, polygon: String?, color: GeofenceColor) =
        GeofenceEntity(
            id = UUID.randomUUID().toString(),
            name = capAreaName(name),
            lat = lat,
            lng = lng,
            radiusMetres = radiusMetres,
            polygon = polygon,
            color = color.id
        )

    fun updateArea(area: GeofenceEntity) {
        launchToCompletion { geofenceDao.upsert(area.copy(name = capAreaName(area.name))) }
    }

    private val _deleteAreaFailed = MutableStateFlow(false)
    val deleteAreaFailed: StateFlow<Boolean> = _deleteAreaFailed.asStateFlow()

    fun dismissDeleteAreaError() {
        _deleteAreaFailed.value = false
    }

    fun deleteArea(area: GeofenceEntity) {
        _deleteAreaFailed.value = false
        launchToCompletion {
            try {
                geofenceDao.deleteWithUses(area)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("GeofenceViewModel", "Could not delete an area", e)
                _deleteAreaFailed.value = true
            }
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

    fun addAssignment(geofenceId: String, trackedDeviceId: String, triggerOn: String, scheduleRules: String, reportAtStart: Boolean) {
        launchToCompletion {
            assignmentDao.upsert(
                GeofenceAssignmentEntity(
                    id = UUID.randomUUID().toString(),
                    geofenceId = geofenceId,
                    trackedDeviceId = trackedDeviceId,
                    triggerOn = triggerOn,
                    scheduleRules = scheduleRules,
                    reportAtStart = reportAtStart
                )
            )
        }
    }

    fun updateAssignment(
        existing: AssignmentWithArea,
        trackedDeviceId: String,
        geofenceId: String,
        triggerOn: String,
        scheduleRules: String,
        reportAtStart: Boolean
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
                    createdAt = existing.createdAt,
                    reportAtStart = reportAtStart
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

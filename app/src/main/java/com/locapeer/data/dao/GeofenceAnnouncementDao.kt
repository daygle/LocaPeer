package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.GeofenceAnnouncementEntity
import kotlinx.coroutines.flow.Flow

/** One contact to tell about one area, joined with the area itself. */
data class AnnouncedArea(
    val geofenceId: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radiusMetres: Int,
    /** Encoded polygon ring; null for a circular area. */
    val polygon: String?,
    val recipientDeviceId: String,
    val triggerOn: String,
    val scheduleRules: String
)

@Dao
interface GeofenceAnnouncementDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(announcements: List<GeofenceAnnouncementEntity>)

    @Query("DELETE FROM geofence_announcements WHERE geofenceId = :geofenceId")
    suspend fun deleteForGeofence(geofenceId: String)

    /** Drop a removed contact, so re-adding them later doesn't silently start telling them again. */
    @Query("DELETE FROM geofence_announcements WHERE recipientDeviceId = :deviceId")
    suspend fun deleteForRecipient(deviceId: String)

    /** Makes [announcements] the whole set for [geofenceId]; an empty list tells nobody. */
    @Transaction
    suspend fun replaceForGeofence(geofenceId: String, announcements: List<GeofenceAnnouncementEntity>) {
        require(announcements.all { it.geofenceId == geofenceId })
        deleteForGeofence(geofenceId)
        upsertAll(announcements)
    }

    @Query("SELECT * FROM geofence_announcements")
    fun observeAll(): Flow<List<GeofenceAnnouncementEntity>>

    @Query(
        """
        SELECT g.id AS geofenceId, g.name AS name, g.lat AS lat, g.lng AS lng,
               g.radiusMetres AS radiusMetres, g.polygon AS polygon,
               a.recipientDeviceId AS recipientDeviceId, a.triggerOn AS triggerOn,
               a.scheduleRules AS scheduleRules
        FROM geofence_announcements a
        INNER JOIN geofences g ON g.id = a.geofenceId
        """
    )
    fun observeAnnouncedAreas(): Flow<List<AnnouncedArea>>
}

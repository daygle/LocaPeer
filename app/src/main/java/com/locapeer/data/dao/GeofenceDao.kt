package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.GeofenceEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface GeofenceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(geofence: GeofenceEntity)

    /** All in one transaction: an import is stored whole, and the screens update once. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(geofences: List<GeofenceEntity>)

    @Delete
    suspend fun delete(geofence: GeofenceEntity)

    @Query("DELETE FROM geofence_assignments WHERE geofenceId = :geofenceId")
    suspend fun deleteAssignments(geofenceId: String)

    @Query("DELETE FROM geofence_announcements WHERE geofenceId = :geofenceId")
    suspend fun deleteAnnouncements(geofenceId: String)

    /** Deletes [geofence] with everything that uses it, or nothing at all. */
    @Transaction
    suspend fun deleteWithUses(geofence: GeofenceEntity) {
        deleteAssignments(geofence.id)
        deleteAnnouncements(geofence.id)
        delete(geofence)
    }

    @Query("SELECT id FROM geofences")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM geofences ORDER BY name ASC")
    fun getAllGeofences(): Flow<List<GeofenceEntity>>
}

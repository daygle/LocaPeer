package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.ProximityAlertEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ProximityAlertDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(alert: ProximityAlertEntity)

    /** Drop a removed contact's proximity alert so it can't reactivate if they're re-added. */
    @Query("DELETE FROM proximity_alerts WHERE peerDeviceId = :peerDeviceId")
    suspend fun deleteForPeer(peerDeviceId: String)

    @Query("SELECT * FROM proximity_alerts")
    fun getAll(): Flow<List<ProximityAlertEntity>>

    @Query("SELECT * FROM proximity_alerts WHERE peerDeviceId = :peerDeviceId LIMIT 1")
    suspend fun getForPeer(peerDeviceId: String): ProximityAlertEntity?

    @Query("SELECT * FROM proximity_alerts WHERE peerDeviceId = :peerDeviceId LIMIT 1")
    fun observeForPeer(peerDeviceId: String): Flow<ProximityAlertEntity?>

    /** Editing the schedule of a new alert must leave it switched off. */
    @Transaction
    suspend fun edit(peerDeviceId: String, change: (ProximityAlertEntity) -> ProximityAlertEntity) {
        val current = getForPeer(peerDeviceId)
        val updated = change(current ?: ProximityAlertEntity(peerDeviceId, active = false))
        require(updated.peerDeviceId == peerDeviceId)
        if (updated != current) upsert(updated)
    }
}

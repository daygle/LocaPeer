package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.PeerSharingConfig
import kotlinx.coroutines.flow.Flow

@Dao
interface PeerSharingConfigDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: PeerSharingConfig)

    @Query("SELECT * FROM peer_sharing_config WHERE peerDeviceId = :peerDeviceId LIMIT 1")
    suspend fun getForPeer(peerDeviceId: String): PeerSharingConfig?

    @Query("SELECT * FROM peer_sharing_config WHERE peerDeviceId = :peerDeviceId LIMIT 1")
    fun observeForPeer(peerDeviceId: String): Flow<PeerSharingConfig?>

    /** Read and write under one Room transaction, including the first edit of a contact.
     *  A concurrent toggle must never replace a newly stored pause or precision setting. */
    @Transaction
    suspend fun edit(peerDeviceId: String, change: (PeerSharingConfig) -> PeerSharingConfig): PeerSharingConfig {
        val current = getForPeer(peerDeviceId) ?: PeerSharingConfig(peerDeviceId)
        val requested = change(current)
        // Pausing cancels a deadline, even when a start request races the pause.
        val updated = if (requested.sharingEnabled) requested else requested.copy(temporaryShareEndsAtEpochSeconds = null)
        require(updated.peerDeviceId == peerDeviceId)
        if (updated != current) upsert(updated)
        return updated
    }

    /** Clear the supervisor claim and its forced alert together when a release is approved. */
    @Query("UPDATE peer_sharing_config SET isMySupervised = 0, notifyOnMissedHeartbeat = 0 WHERE peerDeviceId = :peerDeviceId")
    suspend fun clearSupervision(peerDeviceId: String)

    /**
     * Set or clear the per-peer one-off temporary share expiry. Pass null to clear. The
     * caller is responsible for also scheduling/cancelling [com.locapeer.sharing.TempShareExpiryWorker]
     * - the DAO only stores the value.
     */
    @Query("UPDATE peer_sharing_config SET temporaryShareEndsAtEpochSeconds = :endsAtEpochSeconds WHERE peerDeviceId = :peerDeviceId")
    suspend fun setTemporaryShareEndsAt(peerDeviceId: String, endsAtEpochSeconds: Long?)

    /** Clears the temporary share only if it has actually ended by [nowEpochSeconds]: an
     *  expiry worker already running must not clear a deadline that was just extended. */
    @Query(
        "UPDATE peer_sharing_config SET temporaryShareEndsAtEpochSeconds = NULL " +
            "WHERE peerDeviceId = :peerDeviceId AND temporaryShareEndsAtEpochSeconds <= :nowEpochSeconds"
    )
    suspend fun clearTemporaryShareIfEnded(peerDeviceId: String, nowEpochSeconds: Long)

    @Query("SELECT * FROM peer_sharing_config")
    suspend fun getAll(): List<PeerSharingConfig>

    @Query("SELECT * FROM peer_sharing_config")
    fun observeAll(): Flow<List<PeerSharingConfig>>

    @Query("DELETE FROM peer_sharing_config WHERE peerDeviceId = :peerDeviceId")
    suspend fun deleteForPeer(peerDeviceId: String)
}

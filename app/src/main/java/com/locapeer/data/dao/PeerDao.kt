package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.PeerEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PeerDao {
    @Query("SELECT * FROM peers ORDER BY displayName ASC")
    fun getAllPeers(): Flow<List<PeerEntity>>

    @Query("SELECT * FROM peers WHERE locationRole = 'RECEIVE' OR locationRole = 'SEND_RECEIVE' ORDER BY displayName ASC")
    fun getReceiveContacts(): Flow<List<PeerEntity>>

    @Query("SELECT * FROM peers WHERE locationRole = 'SEND' OR locationRole = 'SEND_RECEIVE' ORDER BY displayName ASC")
    fun getPeersReceivingMyLocation(): Flow<List<PeerEntity>>

    @Query("SELECT * FROM peers WHERE deviceId = :deviceId LIMIT 1")
    suspend fun getPeer(deviceId: String): PeerEntity?

    @Query("SELECT * FROM peers WHERE deviceId = :deviceId LIMIT 1")
    fun observePeer(deviceId: String): Flow<PeerEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeer(peer: PeerEntity)

    /** Targeted rename, so a UI snapshot of the row can't overwrite fields (role, relay,
     *  archive state) that changed in the background since the screen loaded it. */
    @Query("UPDATE peers SET displayName = :displayName WHERE deviceId = :deviceId")
    suspend fun rename(deviceId: String, displayName: String)

    /** Targeted, like [rename]: a contact-settings toggle must not write back a stale role,
     *  relay or archive state that a background event changed meanwhile. */
    @Query("UPDATE peers SET messagingEnabled = :enabled WHERE deviceId = :deviceId")
    suspend fun setMessagingEnabled(deviceId: String, enabled: Boolean)

    /** Targeted, like [rename]; see [setMessagingEnabled]. */
    @Query("UPDATE peers SET locationRole = :role WHERE deviceId = :deviceId")
    suspend fun setLocationRole(deviceId: String, role: String)

    /** Return the previous row so revocation side effects only run for an actual transition. */
    @Transaction
    suspend fun changeSendRole(deviceId: String, enabled: Boolean): PeerEntity? {
        val peer = getPeer(deviceId) ?: return null
        val role = if (enabled) PeerEntity.roleWithSend(peer.locationRole) else when (peer.locationRole) {
            PeerEntity.ROLE_SEND -> PeerEntity.ROLE_NONE
            PeerEntity.ROLE_SEND_RECEIVE -> PeerEntity.ROLE_RECEIVE
            else -> peer.locationRole
        }
        if (role != peer.locationRole) setLocationRole(deviceId, role)
        return peer
    }

    /** Promote only the receive bit of the current role, even if sending changed concurrently. */
    @Query(
        "UPDATE peers SET locationRole = CASE locationRole WHEN 'SEND' THEN 'SEND_RECEIVE' ELSE 'RECEIVE' END " +
            "WHERE deviceId = :deviceId AND locationRole IN ('NONE', 'SEND')"
    )
    suspend fun enableReceive(deviceId: String)

    @Query("DELETE FROM peers WHERE deviceId = :deviceId")
    suspend fun deletePeerById(deviceId: String)

    @Query(
        "UPDATE peers SET isArchived = :archived, " +
            "archivedAt = CASE WHEN :archived = 1 THEN :now ELSE archivedAt END " +
            "WHERE deviceId = :peerId OR publicKeyHex = :peerId"
    )
    suspend fun setArchived(peerId: String, archived: Boolean, now: Long)

    /**
     * Clears the archived flag. Touches only a row that is actually archived, so the per-message
     * callers (send, receive) don't invalidate every peers-table query when nothing changes.
     */
    @Query(
        "UPDATE peers SET isArchived = 0 " +
            "WHERE (deviceId = :peerId OR publicKeyHex = :peerId) AND isArchived = 1"
    )
    suspend fun unarchive(peerId: String)
}

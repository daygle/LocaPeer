package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.HeartbeatEntity
import kotlinx.coroutines.flow.Flow

// Use the sender's latest accepted fix time even if catch-up delivered rows out of order.
// The device/time index is non-unique. At that time select only the last accepted
// row by id, so a rejected fix or a duplicate cannot also appear on the map.
// The chosen row still carries its own receivedAt for the clock-skew-safe overdue check.
// Rejected rows are excluded: they are ingest evidence, not the contact's position.
// Shared with HeartbeatLatestIndexMigrationTest so the query plan check runs the real SQL.
//
// This runs again on every stored ping while the map or the contact list is open, so it must not
// grow with the history: SQLite answers a GROUP BY by reading every index entry of every device.
// `device` steps from one deviceId to the next instead, and each step is a single index seek.
internal const val LATEST_HEARTBEAT_PER_DEVICE_SQL =
    "WITH RECURSIVE device(id) AS (" +
        "SELECT MIN(deviceId) FROM heartbeats WHERE status = 'accepted' " +
        "UNION ALL " +
        "SELECT (SELECT MIN(deviceId) FROM heartbeats WHERE status = 'accepted' AND deviceId > device.id) " +
        "FROM device WHERE device.id IS NOT NULL" +
        ") SELECT h.* FROM device INNER JOIN heartbeats h ON h.id = (" +
        "SELECT candidate.id FROM heartbeats candidate " +
        "WHERE candidate.status = 'accepted' AND candidate.deviceId = device.id " +
        "ORDER BY candidate.timestamp DESC, candidate.id DESC LIMIT 1)"

@Dao
interface HeartbeatDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(heartbeat: HeartbeatEntity)

    /**
     * Insert a batch of heartbeats in a single transaction. Room fires one table
     * invalidation per transaction, so batching a catch-up burst here collapses what
     * would be hundreds of per-row UI refreshes into a handful.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(heartbeats: List<HeartbeatEntity>)

    @Query("SELECT deviceId FROM peers WHERE deviceId IN (:deviceIds)")
    suspend fun existingPeerIds(deviceIds: List<String>): List<String>

    /**
     * [insertAll], minus rows for devices that are no longer contacts. Buffered heartbeats
     * can outlive a contact removal by up to one flush window; checking inside the same
     * transaction means a removal either lands first (rows dropped here) or after (rows
     * wiped by the removal), so a removed contact's history can't reappear as orphans.
     */
    @Transaction
    suspend fun insertAllForExistingPeers(heartbeats: List<HeartbeatEntity>) {
        val known = existingPeerIds(heartbeats.map { it.deviceId }.distinct()).toSet()
        insertAll(heartbeats.filter { it.deviceId in known })
    }

    /**
     * [insertAllForExistingPeers] plus deletion of superseded rows ([deletes] as
     * deviceId to timestamp), in one transaction, so a replaced live point and its
     * replacement swap atomically - the latest pin never steps back to an older fix.
     */
    @Transaction
    suspend fun insertAllForExistingPeersReplacing(
        heartbeats: List<HeartbeatEntity>,
        deletes: List<Pair<String, Long>>
    ) {
        deletes.forEach { (deviceId, timestamp) -> deleteByDeviceAndTimestamp(deviceId, timestamp) }
        insertAllForExistingPeers(heartbeats)
    }

    /**
     * The user's own history view, which must show every stored reading - accepted and
     * rejected - so a gap in the shared trail can be explained from the same timeline.
     */
    @Query("SELECT * FROM heartbeats WHERE deviceId = :deviceId AND timestamp >= :dayStart AND timestamp < :dayEnd ORDER BY timestamp ASC")
    fun getHeartbeatsForDay(deviceId: String, dayStart: Long, dayEnd: Long): Flow<List<HeartbeatEntity>>

    // "Latest position" consumers (own pin, map centring, geofence/proximity baselines)
    // must only ever see an accepted reading: a rejected attempt is a record for history
    // and diagnostics, never a position to show or act on.
    @Query("SELECT * FROM heartbeats WHERE deviceId = :deviceId AND status = 'accepted' ORDER BY timestamp DESC, id DESC LIMIT 1")
    suspend fun getLatestHeartbeat(deviceId: String): HeartbeatEntity?

    @Query("SELECT * FROM heartbeats WHERE deviceId = :deviceId AND status = 'accepted' ORDER BY receivedAt DESC, timestamp DESC, id DESC LIMIT 1")
    suspend fun getLatestReceivedHeartbeat(deviceId: String): HeartbeatEntity?

    @Query("SELECT * FROM heartbeats WHERE deviceId = :deviceId AND status = 'accepted' ORDER BY timestamp DESC, id DESC LIMIT 1")
    fun observeLatestHeartbeat(deviceId: String): Flow<HeartbeatEntity?>

    @Query("SELECT COUNT(*) FROM heartbeats WHERE deviceId = :deviceId AND timestamp = :timestamp")
    suspend fun countByDeviceAndTimestamp(deviceId: String, timestamp: Long): Int

    @Query(LATEST_HEARTBEAT_PER_DEVICE_SQL)
    fun getLatestHeartbeatPerDevice(): Flow<List<HeartbeatEntity>>

    @Query("DELETE FROM heartbeats WHERE timestamp < :before")
    suspend fun deleteOlderThan(before: Long)

    /** Every heartbeat, whatever its timestamp ("Clear all"; a peer's clock can run ahead). */
    @Query("DELETE FROM heartbeats")
    suspend fun deleteAll()

    @Query("DELETE FROM heartbeats WHERE deviceId = :deviceId AND timestamp = :timestamp")
    suspend fun deleteByDeviceAndTimestamp(deviceId: String, timestamp: Long)

    @Query("DELETE FROM heartbeats WHERE deviceId = :deviceId")
    suspend fun deleteAllForDevice(deviceId: String)

    @Query("DELETE FROM heartbeats WHERE deviceId = :deviceId AND timestamp < :before")
    suspend fun deleteOlderThanForDevice(deviceId: String, before: Long)

    /**
     * Drops rejected readings older than [before]. Accepted rows are covered by the user's
     * normal retention policy.
     */
    @Query("DELETE FROM heartbeats WHERE status = 'rejected' AND timestamp < :before")
    suspend fun deleteRejectedOlderThan(before: Long)
}

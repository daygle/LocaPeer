package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.PendingMessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingMessageDao {

    @Query("SELECT * FROM pending_messages WHERE relayUrl = :relayUrl ORDER BY id ASC")
    suspend fun getForRelay(relayUrl: String): List<PendingMessageEntity>

    /** Observable total of queued messages across all relays, surfaced in the relay status
     *  chip / Connection settings so users see "N messages stuck" beyond the connected/disconnected dot. */
    @Query("SELECT COUNT(*) FROM pending_messages")
    fun countAll(): Flow<Int>

    /** Observable list of every queued message (oldest first), used by the drill-in queue screen. */
    @Query("SELECT * FROM pending_messages ORDER BY id ASC")
    fun getAll(): Flow<List<PendingMessageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(msg: PendingMessageEntity)

    @Query("DELETE FROM pending_messages WHERE relayUrl = :relayUrl")
    suspend fun deleteForRelay(relayUrl: String)

    /**
     * Drop every queued event addressed to [pubkey], except the removal and deletion commands
     * named by the three patterns. Each per-contact event carries the contact in a
     * `["p","<hex>"]` tag, and the stored row is the compact `["EVENT", ...]` JSON, so that tag
     * is the only place the recipient appears. A NIP-44 content is base64 and cannot contain a
     * quote or a bracket, so the match cannot land inside a payload, and the kind markers cannot
     * either. Used when a contact is removed: what the user queued while a relay was down must
     * not reach a contact they have since dropped, but the notice that ends the relationship and
     * the deletion requests must still arrive. [pubkey] is lowercased on both sides because the
     * tag is written from the stored key as it is.
     */
    @Query(
        "DELETE FROM pending_messages WHERE LOWER(content) LIKE " +
            "'%[\"p\",\"' || LOWER(:pubkey) || '\"]%' " +
            "AND content NOT LIKE :keepPeerRemoved AND content NOT LIKE :keepDeleteMessages " +
            "AND content NOT LIKE :keepDeleteLocation"
    )
    suspend fun deleteForPubkey(
        pubkey: String,
        keepPeerRemoved: String,
        keepDeleteMessages: String,
        keepDeleteLocation: String
    )

    companion object {
        /** Matches one queued event of [kind]: rows store the compact event JSON. */
        fun kindPattern(kind: Int) = "%\"kind\":$kind%"
    }

    /**
     * Drop queued heartbeat events older than [cutoff] (by enqueue time) for a relay.
     * [heartbeatPattern] matches only HEARTBEAT rows by their serialized `"kind":1040`
     * marker, so queued DMs and SOS alerts are never touched - a stale location is
     * worthless once superseded, but a message must still be delivered. Matched by
     * content substring because pending rows store the raw event JSON (no typed kind
     * column), and the serializer emits compact, stable JSON. The relay client also passes
     * the SOS kind's pattern here to age out stale queued SOS repeats.
     */
    @Query("DELETE FROM pending_messages WHERE relayUrl = :relayUrl AND content LIKE :heartbeatPattern AND createdAt < :cutoff")
    suspend fun deleteStaleHeartbeats(relayUrl: String, heartbeatPattern: String, cutoff: Long)

    /** Cap queued heartbeat events per relay to the newest [keep], so a long offline
     *  stretch can't grow the table without bound. Only heartbeat rows are pruned. */
    @Query(
        "DELETE FROM pending_messages WHERE relayUrl = :relayUrl AND content LIKE :heartbeatPattern " +
            "AND id NOT IN (SELECT id FROM pending_messages WHERE relayUrl = :relayUrl " +
            "AND content LIKE :heartbeatPattern ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun capHeartbeats(relayUrl: String, heartbeatPattern: String, keep: Int)

    @Delete
    suspend fun delete(msg: PendingMessageEntity)

    @Query("DELETE FROM pending_messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** True while a queued row is still there: a flush re-checks each row it read in a batch. */
    @Query("SELECT EXISTS(SELECT 1 FROM pending_messages WHERE id = :id)")
    suspend fun existsById(id: Long): Boolean
}

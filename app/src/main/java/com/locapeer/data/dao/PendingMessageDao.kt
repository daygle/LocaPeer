package com.locapeer.data.dao

import androidx.room.*
import com.locapeer.data.entity.PendingMessageEntity
import com.locapeer.data.entity.QueuedMessage
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingMessageDao {

    /**
     * Ids of a relay's queued rows in the order to send them: first those matching [urgentPattern]
     * (SOS alerts), the newest of them first, so contacts get the alert and the latest position before
     * any backlog. The rest follow, oldest first. A flush loads each row only as it sends it: a row can
     * hold a photo, so a long backlog must not be read into memory at once.
     */
    @Query(
        "SELECT id FROM (SELECT id, substr(content, 1, 400) LIKE :urgentPattern AS urgent " +
            "FROM pending_messages WHERE relayUrl = :relayUrl) " +
            "ORDER BY urgent DESC, CASE WHEN urgent THEN -id ELSE id END"
    )
    suspend fun getSendOrder(relayUrl: String, urgentPattern: String): List<Long>

    /** A queued row, or null once it was sent or purged. */
    @Query("SELECT * FROM pending_messages WHERE id = :id")
    suspend fun getById(id: Long): PendingMessageEntity?

    /** Observable total of queued messages across all relays, surfaced in the relay status
     *  chip / Connection settings so users see "N messages stuck" beyond the connected/disconnected dot. */
    @Query("SELECT COUNT(*) FROM pending_messages")
    fun countAll(): Flow<Int>

    /** Observable list of every queued message (oldest first), used by the drill-in queue screen.
     *  Only the start of each event is read: the ids, time and kind come before its content. */
    @Query("SELECT id, relayUrl, createdAt, substr(content, 1, 400) AS head FROM pending_messages ORDER BY id ASC")
    fun getAll(): Flow<List<QueuedMessage>>

    /** Whether event [eventId] waits for a relay other than [relayUrl]. The id is near the start of
     *  the stored frame, so the media further in is not searched. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM pending_messages WHERE relayUrl != :relayUrl " +
            "AND instr(substr(content, 1, 400), :eventId) > 0)"
    )
    suspend fun isQueuedElsewhere(eventId: String, relayUrl: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(msg: PendingMessageEntity): Long

    @Query("DELETE FROM pending_messages WHERE relayUrl = :relayUrl")
    suspend fun deleteForRelay(relayUrl: String)

    /**
     * Drop every queued event addressed to [pubkey], except the removal and deletion commands
     * named by the three patterns. Each per-contact event carries the contact in a
     * `["p","<hex>"]` tag, and the stored row is the compact `["EVENT", ...]` JSON, so that tag
     * is the only place the recipient appears. The content is a JSON string, so every quote
     * inside it is escaped as `\"` and neither the match nor the kind markers can land inside a
     * payload. Used when a contact is removed: what the user queued while a relay was down must
     * not reach a contact they have since dropped, but the notice that ends the relationship and
     * the deletion requests must still arrive. [pubkey] is lowercased on both sides because the
     * tag is written from the stored key as it is.
     */
    @Query(
        "DELETE FROM pending_messages WHERE instr(LOWER(substr(content, 1, 400)), " +
            "'[\"p\",\"' || LOWER(:pubkey) || '\"]') > 0 " +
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
     * column), and the serializer emits compact, stable JSON. The kind comes before the event's
     * content, so a queued photo is not searched. The relay client also passes
     * the SOS kind's pattern here to age out stale queued SOS repeats.
     */
    @Query("DELETE FROM pending_messages WHERE relayUrl = :relayUrl AND substr(content, 1, 400) LIKE :heartbeatPattern AND createdAt < :cutoff")
    suspend fun deleteStaleHeartbeats(relayUrl: String, heartbeatPattern: String, cutoff: Long)

    /** Cap queued heartbeat events per relay to the newest [keep], so a long offline
     *  stretch can't grow the table without bound. Only heartbeat rows are pruned. */
    @Query(
        "DELETE FROM pending_messages WHERE relayUrl = :relayUrl AND substr(content, 1, 400) LIKE :heartbeatPattern " +
            "AND id NOT IN (SELECT id FROM pending_messages WHERE relayUrl = :relayUrl " +
            "AND substr(content, 1, 400) LIKE :heartbeatPattern ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun capHeartbeats(relayUrl: String, heartbeatPattern: String, keep: Int)

    /** Drop every event queued before [cutoff], of any kind and for any relay. */
    @Query("DELETE FROM pending_messages WHERE createdAt < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long)

    @Delete
    suspend fun delete(msg: PendingMessageEntity)

    @Query("DELETE FROM pending_messages WHERE id = :id")
    suspend fun deleteById(id: Long)
}

package com.locapeer.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.locapeer.data.entity.CircleReceiptEntity
import com.locapeer.data.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

/** Per-member delivery of the user's own circle messages. Every change also updates the message. */
@Dao
interface CircleReceiptDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(receipts: List<CircleReceiptEntity>)

    // As in MessageDao.insert.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessage(message: MessageEntity)

    /** Stores a sent circle message with its copies. Both or neither: a message without copies could
     *  never be sent again. */
    @Transaction
    suspend fun insertMessageWithCopies(message: MessageEntity, copies: List<CircleReceiptEntity>) {
        insertMessage(message)
        insertAll(copies)
    }

    @Query("SELECT * FROM circle_receipts WHERE messageId = :messageId")
    suspend fun getForMessage(messageId: String): List<CircleReceiptEntity>

    /** The copies that count for a circle's messages. One that never reached someone who has since
     *  left the circle is left out: nobody can send it any more. If they come back, so does it. */
    @Query(
        "SELECT * FROM circle_receipts WHERE messageId IN (SELECT id FROM messages WHERE peerId = :circleId) " +
            "AND (state IN ('DELIVERED', 'READ') OR memberPubkey IN " +
            "(SELECT LOWER(memberPubkey) FROM circle_members WHERE circleId = :circleId))"
    )
    fun observeForCircle(circleId: String): Flow<List<CircleReceiptEntity>>

    /** Puts [retries] in place of the failed copies of the same members. A failed copy that is not
     *  sent again, because its member left the circle, stays failed. */
    @Transaction
    suspend fun replaceFailed(messageId: String, retries: List<CircleReceiptEntity>) {
        deleteFailed(messageId, retries.map { it.memberPubkey })
        insertAll(retries)
        updateMessage(messageId)
    }

    @Query("DELETE FROM circle_receipts WHERE messageId = :messageId AND state = 'FAILED' AND memberPubkey IN (:members)")
    suspend fun deleteFailed(messageId: String, members: List<String>)

    /** A relay took the event: SENDING or FAILED -> SENT only. */
    @Transaction
    suspend fun markSent(eventId: String) {
        if (setSent(eventId) > 0) updateMessageOf(eventId)
    }

    /** No relay will take the event: SENDING -> FAILED only. */
    @Transaction
    suspend fun markFailed(eventId: String) {
        if (setFailed(eventId) > 0) updateMessageOf(eventId)
    }

    /** [member] reports that their copy arrived; only the member it was sent to can. */
    @Transaction
    suspend fun markDelivered(eventId: String, member: String) {
        if (setDelivered(eventId, member) > 0) updateMessageOf(eventId)
    }

    /** [member] reports that they read their copy. */
    @Transaction
    suspend fun markRead(eventId: String, member: String) {
        if (setRead(eventId, member) > 0) updateMessageOf(eventId)
    }

    @Query("UPDATE circle_receipts SET state = 'SENT' WHERE eventId = :eventId AND state IN ('SENDING', 'FAILED')")
    suspend fun setSent(eventId: String): Int

    @Query("UPDATE circle_receipts SET state = 'FAILED' WHERE eventId = :eventId AND state = 'SENDING'")
    suspend fun setFailed(eventId: String): Int

    @Query(
        "UPDATE circle_receipts SET state = 'DELIVERED' " +
            "WHERE eventId = :eventId AND memberPubkey = :member AND state NOT IN ('DELIVERED', 'READ')"
    )
    suspend fun setDelivered(eventId: String, member: String): Int

    @Query(
        "UPDATE circle_receipts SET state = 'READ' " +
            "WHERE eventId = :eventId AND memberPubkey = :member AND state != 'READ'"
    )
    suspend fun setRead(eventId: String, member: String): Int

    /** Copies still unsent when the outbox gave up on everything queued before [before]. */
    @Transaction
    suspend fun markFailedOlderThan(before: Long) {
        val messageIds = messagesStillSending(before)
        messageIds.forEach { id ->
            failUnsent(id, before)
            updateMessage(id)
        }
    }

    /** As [MessageDao.markLostFailed], for the copies of circle messages. */
    @Transaction
    suspend fun markLostFailed(before: Long) = lostCopies(before).forEach { markFailed(it) }

    @Query(
        "SELECT eventId FROM circle_receipts WHERE state = 'SENDING' AND queuedAt < :before " +
            "AND NOT EXISTS(SELECT 1 FROM pending_messages WHERE instr(substr(content, 1, 400), eventId) > 0)"
    )
    suspend fun lostCopies(before: Long): List<String>

    @Query("SELECT DISTINCT messageId FROM circle_receipts WHERE state = 'SENDING' AND queuedAt < :before")
    suspend fun messagesStillSending(before: Long): List<String>

    @Query(
        "UPDATE circle_receipts SET state = 'FAILED' " +
            "WHERE messageId = :messageId AND state = 'SENDING' AND queuedAt < :before"
    )
    suspend fun failUnsent(messageId: String, before: Long)

    @Query("SELECT messageId FROM circle_receipts WHERE eventId = :eventId")
    suspend fun messageIdOf(eventId: String): String?

    suspend fun updateMessageOf(eventId: String) {
        messageIdOf(eventId)?.let { updateMessage(it) }
    }

    /** Sets the message to its least advanced copy. A failed one comes first: it needs the user. */
    @Query(
        "UPDATE messages SET deliveryState = (" +
            "SELECT CASE MIN(CASE state WHEN 'FAILED' THEN 0 WHEN 'SENDING' THEN 1 WHEN 'SENT' THEN 2 " +
            "WHEN 'DELIVERED' THEN 3 ELSE 4 END) " +
            "WHEN 0 THEN 'FAILED' WHEN 1 THEN 'SENDING' WHEN 2 THEN 'SENT' WHEN 3 THEN 'DELIVERED' ELSE 'READ' END " +
            "FROM circle_receipts WHERE messageId = :messageId) " +
            "WHERE id = :messageId AND EXISTS(SELECT 1 FROM circle_receipts WHERE messageId = :messageId)"
    )
    suspend fun updateMessage(messageId: String)
}

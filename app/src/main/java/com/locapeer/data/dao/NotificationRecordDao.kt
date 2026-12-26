package com.locapeer.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import com.locapeer.data.entity.NotificationRecordEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface NotificationRecordDao {
    @Insert
    suspend fun insert(record: NotificationRecordEntity)

    @Query("SELECT * FROM notification_history ORDER BY shownAt DESC, id DESC")
    fun observeAll(): Flow<List<NotificationRecordEntity>>

    @Query("DELETE FROM notification_history WHERE shownAt < :before")
    suspend fun deleteOlderThan(before: Long)

    @Query("DELETE FROM notification_history WHERE contactId = :contactId AND shownAt < :before")
    suspend fun deleteForContact(contactId: String, before: Long = Long.MAX_VALUE)

    @Query("DELETE FROM notification_history WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM notification_history")
    suspend fun deleteAll()

    @Query(
        "DELETE FROM notification_history WHERE id NOT IN " +
            "(SELECT id FROM notification_history ORDER BY shownAt DESC, id DESC LIMIT :keep)"
    )
    suspend fun keepNewest(keep: Int)

    /** Adds [record], keeping the table to its newest [keep] rows. */
    @Transaction
    suspend fun add(record: NotificationRecordEntity, keep: Int) {
        insert(record)
        keepNewest(keep)
    }
}

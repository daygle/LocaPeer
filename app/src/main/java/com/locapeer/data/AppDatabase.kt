package com.locapeer.data

import androidx.room.Database
import androidx.room.RoomDatabase
import com.locapeer.data.dao.*
import com.locapeer.data.entity.*

@Database(
    entities = [
        PeerEntity::class,
        HeartbeatEntity::class,
        MessageEntity::class,
        GeofenceEntity::class,
        GeofenceAssignmentEntity::class,
        GeofenceAnnouncementEntity::class,
        ProximityAlertEntity::class,
        PeerSharingConfig::class,
        PendingMessageEntity::class,
        PendingRequestEntity::class,
        CircleEntity::class,
        CircleMemberEntity::class,
        ContactAddReceiptEntity::class,
        MessageReactionEntity::class,
        ReactionOrderEntity::class,
        CircleReceiptEntity::class,
        NotificationRecordEntity::class
    ],
    version = 33,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun peerDao(): PeerDao
    abstract fun heartbeatDao(): HeartbeatDao
    abstract fun messageDao(): MessageDao
    abstract fun circleReceiptDao(): CircleReceiptDao
    abstract fun messageReactionDao(): MessageReactionDao
    abstract fun geofenceDao(): GeofenceDao
    abstract fun geofenceAssignmentDao(): GeofenceAssignmentDao
    abstract fun geofenceAnnouncementDao(): GeofenceAnnouncementDao
    abstract fun proximityAlertDao(): ProximityAlertDao
    abstract fun peerSharingConfigDao(): PeerSharingConfigDao
    abstract fun pendingMessageDao(): PendingMessageDao
    abstract fun pendingRequestDao(): PendingRequestDao
    abstract fun circleDao(): CircleDao
    abstract fun notificationRecordDao(): NotificationRecordDao
    abstract fun contactAddReceiptDao(): ContactAddReceiptDao
}

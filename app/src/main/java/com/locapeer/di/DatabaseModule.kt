package com.locapeer.di

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.locapeer.data.AppDatabase
import com.locapeer.data.DatabaseEncryption
import com.locapeer.data.DeferredOpenHelperFactory
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.GeofenceAnnouncementDao
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.CircleReceiptDao
import com.locapeer.data.dao.MessageReactionDao
import com.locapeer.data.dao.NotificationRecordDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.dao.ProximityAlertDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    /** Public for Settings -> identity erase, which deletes the database files on disk. */
    const val DB_NAME = "locapeer.db"

    /** v2: per-contact opt-in for missed-location alerts. */
    private val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE peer_sharing_config ADD COLUMN notifyOnMissedHeartbeat INTEGER NOT NULL DEFAULT 0"
            )
        }
    }

    /** v3: record GPS altitude for each heartbeat. */
    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE heartbeats ADD COLUMN altitude REAL NOT NULL DEFAULT 0"
            )
        }
    }

    /**
     * v4: geofences become shareable areas. The per-contact tracking (device + trigger +
     * active) moves into a new geofence_assignments table so one area can watch many
     * contacts. Each existing geofence is split into an area row plus a single assignment
     * that preserves its previous behaviour.
     */
    private val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS geofence_assignments (
                    id TEXT NOT NULL PRIMARY KEY,
                    geofenceId TEXT NOT NULL,
                    trackedDeviceId TEXT NOT NULL,
                    triggerOn TEXT NOT NULL,
                    active INTEGER NOT NULL,
                    scheduleRules TEXT NOT NULL DEFAULT '[]',
                    createdAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS index_geofence_assignments_geofenceId_trackedDeviceId " +
                    "ON geofence_assignments (geofenceId, trackedDeviceId)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS index_geofence_assignments_trackedDeviceId " +
                    "ON geofence_assignments (trackedDeviceId)"
            )
            // One assignment per existing geofence, referencing the (soon-to-be-trimmed) area.
            db.execSQL(
                """
                INSERT INTO geofence_assignments (id, geofenceId, trackedDeviceId, triggerOn, active, scheduleRules, createdAt)
                SELECT id || ':a', id, trackedDeviceId, triggerOn, active, '[]', createdAt FROM geofences
                """.trimIndent()
            )
            // Rebuild geofences without the moved columns.
            db.execSQL(
                """
                CREATE TABLE geofences_new (
                    id TEXT NOT NULL PRIMARY KEY,
                    name TEXT NOT NULL,
                    lat REAL NOT NULL,
                    lng REAL NOT NULL,
                    radiusMetres INTEGER NOT NULL,
                    createdAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT INTO geofences_new (id, name, lat, lng, radiusMetres, createdAt) " +
                    "SELECT id, name, lat, lng, radiusMetres, createdAt FROM geofences"
            )
            db.execSQL("DROP TABLE geofences")
            db.execSQL("ALTER TABLE geofences_new RENAME TO geofences")

            // v4 also added scheduleRules to proximity alerts.
            db.execSQL("ALTER TABLE proximity_alerts ADD COLUMN scheduleRules TEXT NOT NULL DEFAULT '[]'")
        }
    }

    /** v5: add missing scheduleRules to geofence assignments and proximity alerts. */
    private val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // This handles both the "broken" v4 (from an upgrade missing the columns)
            // and the "intermediate" v4 (from a fresh install of the code that
            // changed entities but forgot to bump version).
            if (!db.hasColumn("geofence_assignments", "scheduleRules")) {
                db.execSQL("ALTER TABLE geofence_assignments ADD COLUMN scheduleRules TEXT NOT NULL DEFAULT '[]'")
            }
            if (!db.hasColumn("proximity_alerts", "scheduleRules")) {
                db.execSQL("ALTER TABLE proximity_alerts ADD COLUMN scheduleRules TEXT NOT NULL DEFAULT '[]'")
            }
        }
    }

    /**
     * v6: per-peer one-off temporary share. Adds [PeerSharingConfig.temporaryShareEndsAtEpochSeconds]
     * (INTEGER, nullable). A null column is the correct initial state for both fresh installs
     * ("no temp share ever set") and upgraded installs ("never supported temp share"). The
     * per-peer temp-share expiry worker reads this column on its tick.
     */
    private val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE peer_sharing_config ADD COLUMN temporaryShareEndsAtEpochSeconds INTEGER DEFAULT NULL"
            )
        }
    }

    /**
     * v7: client-side circles (groups). Adds a nullable groupId marker to messages (thread key
     * stays in peerId) and two new tables holding circles and their membership. All additive and
     * non-destructive: existing 1:1 messages have groupId = NULL.
     */
    private val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN groupId TEXT DEFAULT NULL")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_groupId ON messages (groupId)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS circles (" +
                    "id TEXT NOT NULL, name TEXT NOT NULL, createdAt INTEGER NOT NULL, " +
                    "creatorPubkey TEXT NOT NULL DEFAULT '', PRIMARY KEY(id))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS circle_members (" +
                    "circleId TEXT NOT NULL, memberPubkey TEXT NOT NULL, " +
                    "PRIMARY KEY(circleId, memberPubkey))"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_circle_members_circleId ON circle_members (circleId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_circle_members_memberPubkey ON circle_members (memberPubkey)")
        }
    }

    /**
     * v8: inline media messages (image/voice). Adds contentType (defaults to 'TEXT' for every
     * existing row) plus nullable mediaBase64 and mediaDurationMs to messages. All additive.
     */
    private val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN contentType TEXT NOT NULL DEFAULT 'TEXT'")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaBase64 TEXT DEFAULT NULL")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaDurationMs INTEGER DEFAULT NULL")
        }
    }

    /**
     * v9: per-fanout NIP-09 deletion for circle messages. Adds nostrEventIdsByMember to messages,
     * a CSV string of `memberPubHex:eventIdHex` pairs captured at send time. Empty default -
     * existing rows (1:1 messages and circle messages sent before this version, where we never
     * tracked per-recipient ids) take the empty map and remain ineligible for remote delete.
     */
    private val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE messages ADD COLUMN nostrEventIdsByMember TEXT NOT NULL DEFAULT ''"
            )
        }
    }

    /**
     * v10: inline file attachments. Adds nullable mediaFilename and mediaMimeType to messages so a
     * FILE row can carry its original name + MIME type for the bubble label and open intent. All
     * additive; existing rows take NULL (they are never FILE rows).
     */
    private val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaFilename TEXT DEFAULT NULL")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaMimeType TEXT DEFAULT NULL")
        }
    }

    /**
     * v11: circle archiving. Mirrors the per-peer isArchived/archivedAt pair so circles can be
     * archived from the Messages screen exactly like 1:1 conversations. Defaults keep every
     * existing circle visible.
     */
    private val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE circles ADD COLUMN isArchived INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE circles ADD COLUMN archivedAt INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * v12: circle membership ordering. Records the created_at of the creator message whose
     * membership was last applied, so an older message delivered later can't roll it back.
     * Existing circles start at 0, so the creator's next message of any age still applies.
     */
    private val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE circles ADD COLUMN membershipUpdatedAt INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * v13: creator-signed circle state (see GroupControl). Existing circles start unsigned
     * (version 0) and keep the earlier rules until their creator's first signed message.
     */
    private val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE circles ADD COLUMN controlVersion INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE circles ADD COLUMN controlSig TEXT NOT NULL DEFAULT ''")
        }
    }

    /**
     * v14: indexes only. heartbeats' single deviceId index becomes (deviceId, timestamp), which
     * every incoming ping's duplicate check and the latest-position/day queries filter on, and
     * messages gains a nostrEventId index for receipts, acks and deletions.
     */
    private val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP INDEX IF EXISTS `index_heartbeats_deviceId`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_heartbeats_deviceId_timestamp` ON `heartbeats` (`deviceId`, `timestamp`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_nostrEventId` ON `messages` (`nostrEventId`)")
        }
    }

    /**
     * v15: receipt for an inbound accept, written in the same transaction as the accept so a
     * process death before the TRACK_ACCEPT reply can resend it without re-applying (and
     * without inferring "already applied" from a peer row that may predate the request).
     */
    private val MIGRATION_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `contact_add_receipts` (`receiptId` TEXT NOT NULL, " +
                    "`appliedAt` INTEGER, `requestSentAt` INTEGER, PRIMARY KEY(`receiptId`))"
            )
        }
    }

    /**
     * v16: polygon geofence areas. A null [GeofenceEntity.polygon] keeps every existing
     * row a circle, so the migration is additive and needs no data conversion.
     */
    private val MIGRATION_15_16 = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE geofences ADD COLUMN polygon TEXT DEFAULT NULL")
        }
    }

    /**
     * v17: emoji reactions plus the wire target they need. `reaction` is this device's own
     * reaction, `peerReaction` the one received from the contact, and `remoteMessageId` the
     * author's logical id of a received circle message (what a reaction on it targets). All
     * nullable and additive: existing rows start with no reaction.
     */
    private val MIGRATION_16_17 = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN reaction TEXT DEFAULT NULL")
            db.execSQL("ALTER TABLE messages ADD COLUMN peerReaction TEXT DEFAULT NULL")
            db.execSQL("ALTER TABLE messages ADD COLUMN remoteMessageId TEXT DEFAULT NULL")
            // Circle reactions: one row per (message, member) so several people can react to the
            // same message and the bubble can name them.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `message_reactions` (" +
                    "`messageId` TEXT NOT NULL, `reactorPubkey` TEXT NOT NULL, " +
                    "`emoji` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`messageId`, `reactorPubkey`))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_message_reactions_messageId` " +
                    "ON `message_reactions` (`messageId`)"
            )
        }
    }

    /**
     * v18: every ingest attempt becomes a stored reading. Adds the capture time/offset,
     * provider, fix age and accept/reject verdict to `heartbeats` (existing rows are
     * accepted, as they were only ever written after the old gate), plus the hourly
     * aggregate table that replaces rejected rows after their 7-day detail window.
     * Purely additive: no existing column or row is rewritten.
     */
    private val MIGRATION_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN capturedAt INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN capturedAtOffsetMinutes INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN source TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN fixAgeSeconds INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN status TEXT NOT NULL DEFAULT 'accepted'")
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN rejectReason TEXT DEFAULT NULL")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `location_reject_aggregates` (" +
                    "`deviceId` TEXT NOT NULL, `hourStartUtcMs` INTEGER NOT NULL, " +
                    "`rejectedCount` INTEGER NOT NULL, `medianAccuracyMeters` REAL NOT NULL, " +
                    "PRIMARY KEY(`deviceId`, `hourStartUtcMs`))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_location_reject_aggregates_hourStartUtcMs` " +
                    "ON `location_reject_aggregates` (`hourStartUtcMs`)"
            )
        }
    }

    /**
     * v19: drops `location_reject_aggregates`. The hourly summaries of old rejected readings
     * were written but never read or shown anywhere, so rejected readings are now simply
     * deleted once their 7-day window ends. Nothing else changes.
     */
    private val MIGRATION_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `location_reject_aggregates`")
        }
    }

    /**
     * v20: indexes `messages.senderPublicKeyHex`. Purge requests and contact removal delete by
     * that column, and without an index each one scanned the whole table (inline media included).
     */
    private val MIGRATION_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_messages_senderPublicKeyHex` " +
                    "ON `messages` (`senderPublicKeyHex`)"
            )
        }
    }

    /**
     * v21: index changes only. Adds (peerId, timestamp) on messages in place of peerId alone,
     * and relayUrl on pending_messages; drops two indices that repeated a primary-key prefix
     * (circle_members.circleId, message_reactions.messageId).
     */
    private val MIGRATION_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP INDEX IF EXISTS `index_messages_peerId`")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_messages_peerId_timestamp` ON `messages` (`peerId`, `timestamp`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_pending_messages_relayUrl` ON `pending_messages` (`relayUrl`)"
            )
            db.execSQL("DROP INDEX IF EXISTS `index_circle_members_circleId`")
            db.execSQL("DROP INDEX IF EXISTS `index_message_reactions_messageId`")
        }
    }

    private val MIGRATION_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `circle_members` ADD COLUMN `admittedAtRevision` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** One covering index serves both unread counts without reading the message rows. */
    private val MIGRATION_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_messages_isRead_isMine_groupId_isBlocked_peerId` " +
                    "ON `messages` (`isRead`, `isMine`, `groupId`, `isBlocked`, `peerId`)"
            )
        }
    }

    /**
     * One covering index for the latest-accepted-reading-per-contact query. It seeks on the
     * status, then walks each deviceId in timestamp order, so MAX(timestamp) is the last entry
     * of each group and the table rows are never read to compute the grouping.
     */
    private val MIGRATION_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_heartbeats_status_deviceId_timestamp` " +
                    "ON `heartbeats` (`status`, `deviceId`, `timestamp`)"
            )
        }
    }

    /** Quoted replies and message edits: two nullable columns on messages. */
    private val MIGRATION_24_25 = object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `replyToId` TEXT DEFAULT NULL")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `editedAt` INTEGER DEFAULT NULL")
        }
    }

    /** v26: which contacts are told when this device's user arrives at or leaves an area. */
    private val MIGRATION_25_26 = object : Migration(25, 26) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `geofence_announcements` (`geofenceId` TEXT NOT NULL, " +
                    "`recipientDeviceId` TEXT NOT NULL, `triggerOn` TEXT NOT NULL, " +
                    "`scheduleRules` TEXT NOT NULL, PRIMARY KEY(`geofenceId`, `recipientDeviceId`))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_geofence_announcements_recipientDeviceId` " +
                    "ON `geofence_announcements` (`recipientDeviceId`)"
            )
        }
    }

    /** v27: how far each member's copy of the user's own circle messages got. */
    private val MIGRATION_26_27 = object : Migration(26, 27) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `circle_receipts` (`eventId` TEXT NOT NULL, `messageId` TEXT NOT NULL, " +
                    "`memberPubkey` TEXT NOT NULL, `state` TEXT NOT NULL, " +
                    "`queuedAt` INTEGER NOT NULL, PRIMARY KEY(`eventId`))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_circle_receipts_messageId` ON `circle_receipts` (`messageId`)"
            )
        }
    }

    /** v28: the caption sent inside a photo or file message. */
    private val MIGRATION_27_28 = object : Migration(27, 28) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaCaption TEXT DEFAULT NULL")
        }
    }

    /** v29: the notifications that were shown, for the Notification History screen. */
    private val MIGRATION_28_29 = object : Migration(28, 29) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `notification_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`shownAt` INTEGER NOT NULL, `title` TEXT NOT NULL, `text` TEXT NOT NULL, `contactId` TEXT)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notification_history_shownAt` ON `notification_history` (`shownAt`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notification_history_contactId` ON `notification_history` (`contactId`)"
            )
        }
    }

    /** v30: geofence and proximity alerts can report a contact who is already there when their schedule starts. */
    private val MIGRATION_29_30 = object : Migration(29, 30) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE geofence_assignments ADD COLUMN reportAtStart INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE proximity_alerts ADD COLUMN reportAtStart INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** Areas get a colour; the ones already there keep the purple they were drawn in. */
    private val MIGRATION_30_31 = object : Migration(30, 31) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE geofences ADD COLUMN color TEXT NOT NULL DEFAULT 'PURPLE'")
        }
    }

    /** Locations carry the emoji their sender chose for their pin. */
    private val MIGRATION_31_32 = object : Migration(31, 32) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE heartbeats ADD COLUMN pinEmoji TEXT NOT NULL DEFAULT ''")
        }
    }

    /**
     * v33: sender ordering for reactions, kept when a reaction is cleared so an older one
     * delivered later cannot restore it. Existing visible reactions need no conversion.
     */
    private val MIGRATION_32_33 = object : Migration(32, 33) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `reaction_orders` (`messageId` TEXT NOT NULL, " +
                    "`reactorPubkey` TEXT NOT NULL, `orderedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`messageId`, `reactorPubkey`))"
            )
        }
    }

    val ALL_MIGRATIONS = arrayOf(
        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
        MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
        MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
        MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21,
        MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26,
        MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31,
        MIGRATION_31_32, MIGRATION_32_33
    )

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            // Encrypted at rest with SQLCipher; prepare() converts an unencrypted database from
            // an earlier version on first open. See DatabaseEncryption. Deferred to the first use,
            // which is off the main thread.
            .openHelperFactory(
                DeferredOpenHelperFactory { SupportOpenHelperFactory(DatabaseEncryption.prepare(context, DB_NAME)) }
            )
            // The app is live on Google Play, so every schema change from here on
            // must bump the version and ship a Migration - in-place edits to an
            // existing version leave installed devices with a mismatched schema
            // that crashes Room's validation on launch. There is deliberately no
            // destructive upgrade fallback: a missing migration must crash in
            // testing, not silently wipe user data. Downgrades (installing an
            // older build over a newer database) have no migration path, so that
            // direction still rebuilds destructively rather than crash-looping.
            .addMigrations(*ALL_MIGRATIONS)
            .fallbackToDestructiveMigrationOnDowngrade(true)
            .build()

    @Provides fun providePeerDao(db: AppDatabase): PeerDao = db.peerDao()
    @Provides fun provideHeartbeatDao(db: AppDatabase): HeartbeatDao = db.heartbeatDao()
    @Provides fun provideMessageDao(db: AppDatabase): MessageDao = db.messageDao()
    @Provides fun provideCircleReceiptDao(db: AppDatabase): CircleReceiptDao = db.circleReceiptDao()
    @Provides fun provideMessageReactionDao(db: AppDatabase): MessageReactionDao = db.messageReactionDao()
    @Provides fun provideGeofenceDao(db: AppDatabase): GeofenceDao = db.geofenceDao()
    @Provides fun provideGeofenceAssignmentDao(db: AppDatabase): GeofenceAssignmentDao = db.geofenceAssignmentDao()
    @Provides fun provideGeofenceAnnouncementDao(db: AppDatabase): GeofenceAnnouncementDao = db.geofenceAnnouncementDao()
    @Provides fun provideProximityAlertDao(db: AppDatabase): ProximityAlertDao = db.proximityAlertDao()
    @Provides fun providePeerSharingConfigDao(db: AppDatabase): PeerSharingConfigDao = db.peerSharingConfigDao()
    @Provides fun providePendingMessageDao(db: AppDatabase): PendingMessageDao = db.pendingMessageDao()
    @Provides fun providePendingRequestDao(db: AppDatabase): PendingRequestDao = db.pendingRequestDao()
    @Provides fun provideNotificationRecordDao(db: AppDatabase): NotificationRecordDao = db.notificationRecordDao()
    @Provides fun provideCircleDao(db: AppDatabase): CircleDao = db.circleDao()
}

/** Whether [table] already has [column]. The cursor is closed even when reading it throws. */
private fun SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean =
    query("PRAGMA table_info($table)").use { cursor ->
        val nameIndex = cursor.getColumnIndexOrThrow("name")
        while (cursor.moveToNext()) {
            if (cursor.getString(nameIndex) == column) return@use true
        }
        false
    }

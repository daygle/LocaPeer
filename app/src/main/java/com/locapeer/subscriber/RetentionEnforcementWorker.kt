package com.locapeer.subscriber

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.locapeer.beacon.PurgeRequestPayload
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.messaging.MediaCache
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.util.concurrent.TimeUnit

private const val TAG = "RetentionWorker"
// Unactioned incoming track requests older than this are dropped as abandoned/spam.
private const val PENDING_REQUEST_TTL_DAYS = 30L
// Events queued this long for a relay that never came back are dropped, so a dead relay can't
// collect messages and photos without end. Matches how far back a device catches up.
private const val OUTBOX_TTL_DAYS = 30L

@HiltWorker
class RetentionEnforcementWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val prefs: AppPreferences,
    private val configDao: PeerSharingConfigDao,
    private val peerDao: PeerDao,
    private val heartbeatDao: HeartbeatDao,
    private val messageDao: MessageDao,
    private val circleReceiptDao: com.locapeer.data.dao.CircleReceiptDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val pendingRequestDao: PendingRequestDao,
    private val pendingMessageDao: PendingMessageDao,
    private val notificationRecordDao: com.locapeer.data.dao.NotificationRecordDao,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // All of it runs inside the try: a DataStore or database read that failed before the
        // purge work used to throw out of doWork(), which WorkManager records as a permanent
        // failure - so that day's purge, the rejected-reading sweep and the abandoned-request
        // TTL cleanup were skipped with no retry.
        return try {
            val settings = prefs.settings.first()
            // The defaults would delete what the user may have chosen to keep.
            if (settings.unreadable) return Result.retry()
            val peers = peerDao.getAllPeers().first()
            // Every contact, not only those with a stored settings row: the row is created the
            // first time any per-contact setting is changed, so a contact never touched has none.
            // The screens show the entity defaults (location kept 30 days) for such a contact,
            // so looping over stored rows alone meant that default was never actually enforced.
            val storedConfigs = configDao.getAll().associateBy { it.peerDeviceId }
            val configs = peers.map { peer ->
                storedConfigs[peer.deviceId] ?: PeerSharingConfig(peerDeviceId = peer.deviceId)
            }
            val peerMap = peers.associateBy { it.deviceId }

            val outboxCutoff = System.currentTimeMillis() - OUTBOX_TTL_DAYS * 24 * 3600 * 1000L
            pendingMessageDao.deleteOlderThan(outboxCutoff)
            // Nothing will send these any more, so stop showing them as "sending".
            circleReceiptDao.markFailedOlderThan(outboxCutoff)
            messageDao.markFailedOlderThan(outboxCutoff)
            // Age out stale incoming track requests (never actioned) regardless of retention
            // settings, so the table and its notifications can't grow without bound from a
            // stranger cycling keys. Runs before the no-retention early-out below.
            pendingRequestDao.deleteOlderThan(
                System.currentTimeMillis() - PENDING_REQUEST_TTL_DAYS * 24 * 3600 * 1000L
            )

            notificationRecordDao.deleteOlderThan(
                com.locapeer.notifications.NotificationHistory.cutoff(
                    System.currentTimeMillis(), settings.localLocationRetentionDays
                )
            )

            val hasLocalWork =
                settings.localLocationRetentionDays > 0 || settings.localMessageRetentionDays > 0
            val hasRemoteWork = configs.any {
                it.retentionDaysLocation > 0 || it.retentionDaysMessages > 0
            }
            // Rejected readings have their own fixed policy, independent of user retention
            // and of any remote-purge work, so this runs before the early-outs below.
            heartbeatDao.deleteRejectedOlderThan(
                RejectedReadingRetention.cutoff(System.currentTimeMillis())
            )

            if (!hasLocalWork && !hasRemoteWork) return Result.success()

            // Local retention (always global, applies to data we've received)
            if (settings.localLocationRetentionDays > 0) {
                val cutoffMs = System.currentTimeMillis() - settings.localLocationRetentionDays * 86_400_000L
                heartbeatDao.deleteOlderThan(cutoffMs)
                Log.d(TAG, "Purged local location data older than ${settings.localLocationRetentionDays} days")
            }

            if (settings.localMessageRetentionDays > 0) {
                val cutoffMs = System.currentTimeMillis() - settings.localMessageRetentionDays * 86_400_000L
                messageDao.deleteOlderThan(cutoffMs)
                // Reactions on the purged rows would otherwise linger as orphans.
                messageReactionDao.deleteOrphans()
                // Purge decrypted media staged in the cache for any now-deleted message.
                MediaCache.clearDecryptedMedia(applicationContext)
                Log.d(TAG, "Purged local messages older than ${settings.localMessageRetentionDays} days")
            }

            // Local deletion must not depend on the Keystore being available.
            if (!hasRemoteWork) return Result.success()
            val (_, pubHex) = keyManager.ensureKeypair()

            // Per-peer remote purges
            for (cfg in configs) {
                if (isStopped) return Result.retry()
                val peer = peerMap[cfg.peerDeviceId] ?: continue

                // Location purge: only meaningful for peers who actually keep our heartbeats
                if (cfg.retentionDaysLocation > 0 &&
                    (peer.locationRole == PeerEntity.ROLE_SEND || peer.locationRole == PeerEntity.ROLE_SEND_RECEIVE)
                ) {
                    val cutoffMs = System.currentTimeMillis() - cfg.retentionDaysLocation * 86_400_000L
                    publishPurge(
                        recipientPubKeyHex = peer.publicKeyHex,
                        deleteOlderThanMs = cutoffMs,
                        kind = NostrEventKind.PURGE_REQUEST,
                        pubHex = pubHex
                    )
                }

                // Message purge: any peer we have chatted with could be holding messages
                if (cfg.retentionDaysMessages > 0) {
                    val cutoffMs = System.currentTimeMillis() - cfg.retentionDaysMessages * 86_400_000L
                    publishPurge(
                        recipientPubKeyHex = peer.publicKeyHex,
                        deleteOlderThanMs = cutoffMs,
                        kind = NostrEventKind.MESSAGE_PURGE_REQUEST,
                        pubHex = pubHex
                    )
                }
            }
            Log.d(TAG, "Remote purge requests checked for ${configs.size} peers")

            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Retention run failed; it will be retried", e)
            Result.retry()
        }
    }

    private suspend fun publishPurge(
        recipientPubKeyHex: String,
        deleteOlderThanMs: Long,
        kind: Int,
        pubHex: String
    ) {
        val payload = Json.encodeToString(
            PurgeRequestPayload(deviceId = pubHex, deleteOlderThanMs = deleteOlderThanMs)
        )
        relayClient.publishEvent(
            NostrEvent.rumor(
                pubKeyHex = pubHex,
                kind = kind,
                content = payload,
                tags = listOf(listOf("p", recipientPubKeyHex)),
                crypto = crypto
            )
        )
    }

    companion object {
        private const val WORK_NAME = "retention_enforcement"

        fun schedule(workManager: WorkManager) {
            // Retention cleanup is background housekeeping, not time-critical: deleting
            // history that is already days old can wait a few hours for the battery to
            // recover. Deferring it while the battery is low avoids a daily DB scan plus
            // per-peer crypto and relay publishes exactly when power is scarcest, with no
            // user-visible change to the (day-granularity) retention windows.
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<RetentionEnforcementWorker>(1, TimeUnit.DAYS)
                .setConstraints(constraints)
                .build()
            // UPDATE keeps the current periodic schedule and run history but re-applies the
            // work spec, so installs that enqueued this before the battery constraint existed
            // pick it up (KEEP silently left them on the old, unconstrained spec).
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}

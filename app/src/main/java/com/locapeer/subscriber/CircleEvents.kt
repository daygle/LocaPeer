package com.locapeer.subscriber

import android.content.Context
import android.util.Log
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.settings.LeftCircle
import com.locapeer.nostr.NostrEvent
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CircleEvents"
/**
 * Whether a message for a circle the user left is a genuine re-invite rather than a straggler or an
 * ownership claim. The envelope must present the sender as the creator, and only the owner recorded
 * when we left may re-add us, with a message newer than the leave - so a replayed old creator
 * message can't rejoin either. Records with no recorded owner (a circle that predates ownership,
 * or one stored by an older version) instead need a valid creator signature, which proves the
 * claimed creator authored the membership, and must be newer than the leave when that is known.
 */
internal fun isCircleReinvite(
    left: LeftCircle,
    senderPubkey: String,
    claimedCreator: String,
    eventCreatedAt: Long,
    signedVersion: Long
): Boolean {
    if (!claimedCreator.equals(senderPubkey, ignoreCase = true)) return false
    if (left.creatorPubkey.isEmpty()) {
        if (signedVersion <= 0) return false
        return left.leftAt <= 0 || eventCreatedAt > left.leftAt
    }
    if (!senderPubkey.equals(left.creatorPubkey, ignoreCase = true)) return false
    return left.controlVersion?.let { signedVersion > it } ?: (eventCreatedAt > left.leftAt)
}

/** What a disband notice that arrived before its circle means for a message creating that circle. */
internal enum class PendingDisbandOutcome {
    /** The notice isn't from this circle's proven creator: keep it, deliver the message. */
    NOT_APPLICABLE,
    /** A newer message from the creator: the notice is stale, drop it and deliver. */
    SUPERSEDED,
    /** The creator disbanded this circle after the message: drop the message and the circle. */
    APPLY
}

/**
 * Decides a pending disband ([pending]: signed sender and event time) against a message that would
 * create its circle. Only the circle's creator can disband it, and the creator is proven by a valid
 * signature ([signedVersion] > 0) or by sending the message themselves; anything else leaves the
 * notice unused, so a member can't pre-empt someone else's circle with one.
 */
internal fun pendingDisbandOutcome(
    pending: LeftCircle,
    claimedCreator: String,
    senderPubkey: String,
    eventCreatedAt: Long,
    signedVersion: Long
): PendingDisbandOutcome {
    if (!claimedCreator.equals(pending.creatorPubkey, ignoreCase = true)) return PendingDisbandOutcome.NOT_APPLICABLE
    val fromCreator = senderPubkey.equals(claimedCreator, ignoreCase = true)
    if (signedVersion <= 0 && !fromCreator) return PendingDisbandOutcome.NOT_APPLICABLE
    val newer = pending.controlVersion?.let { signedVersion > it }
        ?: (fromCreator && eventCreatedAt > pending.leftAt)
    return if (newer) PendingDisbandOutcome.SUPERSEDED else PendingDisbandOutcome.APPLY
}

/** Handles contacts leaving a circle and owners disbanding one. */
@Singleton
class CircleEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keyManager: KeyManager,
    private val messageDao: MessageDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val peerDao: PeerDao,
    private val circleDao: CircleDao,
    private val prefs: AppPreferences,
    private val drafts: com.locapeer.messaging.AttachmentDrafts
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * A member left one of our circles: drop them from its membership so we stop fanning messages
     * to them (the reduced list propagates to the rest of the circle on our next message). Only
     * acts for a circle WE created, and only removes the signed sender, so a contact can neither
     * evict a third party nor alter a circle they don't own.
     */
    suspend fun processCircleLeave(event: NostrEvent) {
        peerDao.getPeer(event.pubkey) ?: return  // known contacts only
        val payload = try {
            json.decodeFromString<com.locapeer.circles.CircleLeavePayload>(event.content)
        } catch (e: Exception) { return }
        val (_, myPub) = keyManager.ensureKeypair()
        if (!circleDao.removeMemberForLeave(payload.gid, event.pubkey, myPub, payload.controlVersion)) return
        Log.d(TAG, "Removed ${event.pubkey} from circle ${payload.gid} after they left")
    }

    /**
     * The circle's creator disbanded it ("Delete for Everyone" on their device). Only the circle's
     * recorded creator may disband it, and only for a circle we already hold; we then drop our copy
     * and record the removal so a member's straggler message can't re-create it. Circles with no
     * recorded creator can't be disbanded remotely - there is no owner to authenticate the notice.
     */
    suspend fun processCircleDisband(event: NostrEvent) {
        peerDao.getPeer(event.pubkey) ?: return  // known contacts only
        val payload = try {
            json.decodeFromString<com.locapeer.circles.CircleDisbandPayload>(event.content)
        } catch (e: Exception) { return }
        if (!com.locapeer.messaging.GroupWire.isCircleId(payload.gid)) return
        val version = payload.controlVersion
        if (version != null && version <= 0L) return
        val circle = circleDao.getCircle(payload.gid)
        if (circle == null) {
            // Not here yet: the control catch-up can replay the notice before the message
            // catch-up delivers the circle. Keep it, bound to its signed sender, so the circle is
            // dropped on arrival if it turns out to be theirs (see [applyPendingDisband]).
            val createdAt = minOf(event.createdAt, Instant.now().epochSecond)
            prefs.addPendingCircleDisband(payload.gid, event.pubkey, createdAt, version)
            return
        }
        if (circle.creatorPubkey.isBlank() ||
            !circle.creatorPubkey.equals(event.pubkey, ignoreCase = true)
        ) return
        if (version != null) {
            if (version < circle.controlVersion) return
        } else if (event.createdAt < circle.membershipUpdatedAt) return
        recordCircleRemoved(payload.gid, circle.creatorPubkey, version)
        messageDao.deleteAllForGroup(payload.gid)
        messageReactionDao.deleteOrphans()
        circleDao.clearMembers(payload.gid)
        circleDao.deleteCircle(payload.gid)
        com.locapeer.messaging.MediaCache.forgetDeletedMedia(context)
        drafts.forget(context, payload.gid)
        Log.d(TAG, "Removed circle ${payload.gid} after its creator disbanded it")
    }

    private suspend fun recordCircleRemoved(circleId: String, creatorPubkey: String, controlVersion: Long? = null) {
        prefs.addLeftCircle(circleId, creatorPubkey, controlVersion)
    }

    /**
     * Applies a disband notice that arrived before its circle. Returns true when [group] belongs to
     * a circle its proven creator already disbanded, in which case the caller must drop the message
     * instead of creating the circle. The creator is proven by a valid signature
     * ([signedVersion] > 0) or by being the sender; a notice from anyone else never applies, so a
     * member can't pre-empt another person's circle. A creator message newer than the notice
     * supersedes it.
     */
    suspend fun applyPendingDisband(
        group: com.locapeer.messaging.GroupMessage,
        event: NostrEvent,
        signedVersion: Long
    ): Boolean {
        val pending = prefs.pendingCircleDisbands.first()[group.gid] ?: return false
        val outcome = pendingDisbandOutcome(
            pending, group.creator, event.pubkey, event.createdAt, signedVersion
        )
        if (outcome == PendingDisbandOutcome.NOT_APPLICABLE) return false
        prefs.removePendingCircleDisband(group.gid)
        if (outcome == PendingDisbandOutcome.SUPERSEDED) return false
        recordCircleRemoved(group.gid, group.creator, pending.controlVersion)
        Log.d(TAG, "Dropped circle ${group.gid}: its creator had already disbanded it")
        return true
    }
}

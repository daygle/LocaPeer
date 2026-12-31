package com.locapeer.subscriber

import android.content.Context
import android.util.Log
import com.locapeer.R
import com.locapeer.beacon.PurgeRequestPayload
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.DeliveryState
import com.locapeer.data.entity.MessageEntity
import com.locapeer.messaging.DeliveryAckPayload
import com.locapeer.messaging.MAX_MESSAGE_ID_CHARS
import com.locapeer.messaging.MessageEditPayload
import com.locapeer.messaging.isAcceptableEdit
import com.locapeer.messaging.isEditableBySigner
import com.locapeer.messaging.isEventIdHex
import com.locapeer.messaging.editOrderingTime
import com.locapeer.messaging.MessageReplyPayload
import com.locapeer.messaging.ReactionPayload
import com.locapeer.messaging.ReadReceiptPayload
import com.locapeer.messaging.reactionOrderingTime
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "MessageEvents"
// Cap on remembered "delete this message" targets that have not arrived yet.
private const val MAX_EARLY_DELETIONS = 500
// Flood cap: a hostile known contact can materialise unlimited circles. Above this total, further
// NEW ones are dropped silently. Known circles are exempt.
private const val MAX_REMOTE_CIRCLES = 100
// Ceiling on a decrypted DM. The largest legitimate payload is a capped image nested in a
// circle envelope (~210 KB of Base64 + JSON); anything far beyond that is hostile. Without a
// bound, a contact could store a multi-megabyte row that overflows Android's 2 MB
// CursorWindow and crashes every screen that loads the conversation.
private const val MAX_DM_PLAINTEXT_CHARS = 512 * 1024
// Bounds on the sender-controlled parts of a circle envelope that get persisted.
private const val MAX_CIRCLE_MEMBERS = 256
// Cap on how many "e" tags of one NIP-09 deletion event are processed. Each tag costs a
// database lookup on the ordered event pipeline, and the tag list is sender-controlled.
private const val MAX_DELETION_TARGETS = 100

/** Handles chat and circle messages, and the receipts, reactions, edits, replies and deletions about them. */
@Singleton
class MessageEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val relayClient: NostrRelayClient,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val messageDao: MessageDao,
    private val circleReceiptDao: com.locapeer.data.dao.CircleReceiptDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val peerDao: PeerDao,
    private val circleDao: CircleDao,
    private val prefs: AppPreferences,
    private val messageNotifier: com.locapeer.messaging.MessageNotifier,
    private val circleEvents: CircleEvents
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * "senderPubkey:eventId" of messages a contact asked to delete before the message itself
     * arrived. The deletion and the message come from separate catch-up subscriptions, so
     * after an offline stretch the deletion can be delivered first; without this the message
     * would then be stored although its sender already deleted it. Touched only from the
     * ordered event collector.
     */
    private val earlyDeletions = LinkedHashSet<String>()

    /** Replies whose quote can't be shown yet. Touched only from the ordered collector. */
    private val waitingReplies = WaitingReplies()

    /** Edits and reactions that arrived out of order. Touched only from the ordered collector. */
    private val earlyEvents = EarlyMessageEvents()

    suspend fun processMsgPurgeRequest(event: NostrEvent) {
        peerDao.getPeer(event.pubkey) ?: return
        val payload = try { json.decodeFromString<PurgeRequestPayload>(event.content) } catch (e: Exception) { return }
        if (payload.deviceId != event.pubkey) return
        val deleted = messageDao.deleteOlderThanFromSender(payload.deviceId, payload.deleteOlderThanMs)
        // Only touch the caches when rows actually went. A repeated purge of rows that are
        // already gone would otherwise clear every decoded thumbnail - making every image bubble
        // in every chat decode again - whenever the sender chooses to resend this request.
        if (deleted > 0) {
            // Their messages can be in circles too, not only in the chat with them.
            messageNotifier.refreshAll()
            // Reactions on the rows the peer asked us to purge would otherwise linger as orphans.
            messageReactionDao.deleteOrphans()
            com.locapeer.messaging.MediaCache.forgetDeletedMedia(context)
        }
        Log.d(TAG, "Purged $deleted messages from ${payload.deviceId} before ${payload.deleteOlderThanMs}ms")
    }

    /** Maps a [com.locapeer.messaging.MediaKind] to its stored [MessageType], or null for an
     *  unrecognised kind so the caller can fall through to the plain-text path instead of
     *  synthesising a bogus media bubble. */
    private fun mediaContentType(kind: String): String? = when (kind) {
        com.locapeer.messaging.MediaKind.IMAGE -> com.locapeer.data.entity.MessageType.IMAGE
        com.locapeer.messaging.MediaKind.AUDIO -> com.locapeer.data.entity.MessageType.AUDIO
        com.locapeer.messaging.MediaKind.FILE -> com.locapeer.data.entity.MessageType.FILE
        else -> null
    }

    /** Localized conversation-list / notification preview for an inline media message. */
    private fun mediaPreview(media: com.locapeer.messaging.MediaMessage): String = when (media.kind) {
        com.locapeer.messaging.MediaKind.IMAGE -> context.getString(R.string.chat_preview_photo)
        com.locapeer.messaging.MediaKind.AUDIO -> context.getString(R.string.chat_preview_voice)
        else -> if (media.filename.isNullOrBlank()) context.getString(R.string.chat_preview_file)
            else context.getString(R.string.chat_preview_file_named, media.filename)
    }

    suspend fun processDmInBackground(event: NostrEvent) {
        // Received rows are keyed by the event id itself, so this is an indexed PK lookup.
        if (messageDao.existsById(event.id)) {
            resendDeliveryAck(event)
            return
        }
        val sender = peerDao.getPeer(event.pubkey) ?: return
        // The sender already deleted this message (their deletion was replayed first).
        if (earlyDeletions.remove(earlyDeletionKey(event.pubkey, event.id))) return
        val isBlocked = !sender.messagingEnabled
        val plaintext = event.content
        if (plaintext.length > MAX_DM_PLAINTEXT_CHARS) {
            Log.w(TAG, "Dropping oversized DM ${event.id.take(16)} from ${event.pubkey}: ${plaintext.length} chars")
            return
        }
        // The signed created_at is the sender's clock. Clamp it to arrival time so a contact with
        // a fast (or deliberately future) clock can't pin their conversation to the top of the
        // list or slip a message past an archive, mirroring the heartbeat future-skew clamp.
        val messageTimestampMs = minOf(event.createdAt * 1000L, System.currentTimeMillis())

        // Circle (group) message: materialise the circle locally and thread by circle id. Only
        // accepted from known, non-blocked contacts (same trust gate as 1:1), so a stranger can't
        // spam you by inventing a "group".
        //
        // The text payload may also be a nested media-in-group envelope (senders wrap
        // `MediaWire.encode(...)` inside `GroupMessage.text` for image/voice sharing). Detect
        // that here so the DB row carries `contentType=IMAGE/AUDIO` plus the media bytes, and
        // the conversation-list preview shows "📷 Photo" / "🎤 Voice" rather than the raw
        // Base64 magic blob. See `MessagingViewModel.sendGroupMedia` for the matching sender.
        val group = com.locapeer.messaging.GroupWire.decode(plaintext)
        // A malformed group envelope must never fall through to the plain-text row: its raw
        // magic/JSON would otherwise surface as a 1:1 message.
        if (group == null && com.locapeer.messaging.GroupWire.isEnvelope(plaintext)) return
        if (group != null) {
            if (isBlocked) return
            val (_, myPubHex) = keyManager.ensureKeypair()
            // Drop our own fan-out copy echoed back by a relay, and ignore a group we're not in.
            if (event.pubkey == myPubHex || !group.members.contains(myPubHex)) return
            // Creator-signed circle state: a bad signature is a forgery or corruption, so drop the
            // message rather than deliver it into a circle whose creator it misrepresents.
            val signedVersion = if (group.csig.isEmpty()) 0L else {
                if (!com.locapeer.messaging.GroupControl.verify(
                        crypto, group.csig, group.gid, group.creator, group.cver, group.members, group.gname
                    )
                ) {
                    Log.w(TAG, "Dropping circle message for ${group.gid} from ${event.pubkey}: invalid creator signature")
                    return
                }
                group.cver
            }
            // If the user explicitly left this circle, don't let a straggler re-create it. Only a
            // newer message from the owner recorded at leave time that still lists us counts as a
            // re-invite: clear the leave record and rejoin. Another contact claiming to be the
            // creator, an older replayed owner message, or a member's fan-out copy stays dropped.
            // Read only for circle traffic. A failed read must never look like an empty
            // leave history, or block unrelated updates behind a startup barrier.
            val leftRecord = prefs.leftCircles.first()[group.gid]
            if (leftRecord != null) {
                if (isCircleReinvite(leftRecord, event.pubkey, group.creator, event.createdAt, signedVersion)) {
                    prefs.removeLeftCircle(group.gid)
                } else {
                    return
                }
            }
            // For a circle we already know, only the recorded creator or a locally-known member
            // may post into the thread. The envelope's member list is sender-controlled, so
            // without this gate a member the creator has since removed (who still knows the gid)
            // could keep injecting messages into a thread the user believes is circle-private.
            // Circles that predate the creator field (blank creator) keep the old open behaviour.
            val knownCircle = circleDao.getCircle(group.gid)
            if (knownCircle == null && circleEvents.applyPendingDisband(group, event, signedVersion)) return
            // The signer of a valid creator signature is the proven creator. If the recorded
            // creator is only another member's unconfirmed claim, let them through so their signed
            // state can replace it (see GroupControl.decide).
            val provenCreatorOverridingClaim = knownCircle != null && signedVersion > 0 &&
                event.pubkey == group.creator && knownCircle.controlVersion == 0L &&
                knownCircle.membershipUpdatedAt == 0L &&
                !knownCircle.creatorPubkey.equals(myPubHex, ignoreCase = true)
            if (knownCircle != null && knownCircle.creatorPubkey.isNotBlank() &&
                event.pubkey != knownCircle.creatorPubkey && !provenCreatorOverridingClaim &&
                !circleDao.getMemberPubkeys(group.gid).contains(event.pubkey)
            ) {
                Log.w(TAG, "Dropping circle message for ${group.gid} from non-member ${event.pubkey}")
                return
            }
            // Flood cap: only a brand-new circle grows the table, so a hostile known contact
            // inventing endless gids can't balloon it. Messages into already-known circles
            // are unaffected.
            if (knownCircle == null && circleDao.countCircles() >= MAX_REMOTE_CIRCLES) {
                Log.w(TAG, "Dropping new circle ${group.gid}: circle cap reached")
                return
            }
            if (group.members.size > MAX_CIRCLE_MEMBERS) {
                Log.w(TAG, "Dropping circle message for ${group.gid}: ${group.members.size} members")
                return
            }
            // Bound the sender-chosen name before it is stored: no unbounded peer string may be
            // rendered.
            val circleName = group.gname.take(MAX_CIRCLE_NAME_CHARS)
            circleDao.materialiseFromRemote(
                circleId = group.gid,
                name = circleName,
                creatorPubkey = group.creator,
                senderPubkey = event.pubkey,
                // Never store our own pubkey as a member row: locally created circles keep only
                // the OTHER participants, so counts and the edit screen stay consistent across
                // created and materialised circles. Send-side fan-out re-appends self on the wire.
                memberPubkeys = group.members.filter { it != myPubHex },
                // Clamped to now: a creator with a fast clock must not freeze later updates.
                eventCreatedAt = minOf(event.createdAt, Instant.now().epochSecond),
                signedVersion = signedVersion,
                signedSig = group.csig,
                selfPubkey = myPubHex
            )
            // Auto-unarchive on receive, mirroring the 1:1 peer path: a fresh message pulls the
            // circle back onto the Circles tab, but a late-arriving/queued message that predates
            // an explicit archive action doesn't silently undo it.
            val circleRow = circleDao.getCircle(group.gid)
            circleRow?.let {
                if (it.isArchived && messageTimestampMs > it.archivedAt) {
                    circleDao.unarchive(group.gid)
                }
            }
            // Notify under the name the circle actually has. The envelope's name is
            // sender-chosen, and materialiseFromRemote ignores it unless the creator sent it, so
            // a member could otherwise title the notification with a name the circle never had.
            val notifyName = circleRow?.name ?: circleName
            // The logical id is what circle reactions target. It is sender-chosen, so a member
            // reusing an id already held in this circle (to capture reactions meant for another
            // message) has it dropped: the first message to claim an id keeps it.
            val logicalId = group.mid.ifBlank { null }
                ?.takeIf { messageDao.findCircleReactionTarget(it, group.gid) == null }
            // A reply quotes an earlier message of this circle by its logical id. Until that message
            // is here (see linkWaitingReplies) the reply is shown without a quote.
            val replyToId = group.rto.ifBlank { null }
                ?.let { messageDao.findCircleReactionTarget(it, group.gid)?.id }
            val innerMedia = com.locapeer.messaging.MediaWire.decode(group.text)
            // Validate `kind` against the recognised union before consuming the media branch.
            // An unknown kind (a future type, hand-crafted garbage, etc.) returns null here and
            // falls through to the text-render path, so the user sees a real media bubble only for
            // kinds this app actually understands (image / voice / file) - never a fake voice note
            // synthesised from an unknown payload.
            val innerType = innerMedia?.let { mediaContentType(it.kind) }
            if (innerMedia != null && innerType != null) {
                val preview = com.locapeer.messaging.MediaWire.captionPreview(innerMedia) ?: mediaPreview(innerMedia)
                messageDao.insert(
                    MessageEntity(
                        id = event.id,
                        peerId = group.gid,
                        senderPublicKeyHex = event.pubkey,
                        content = preview,
                        timestamp = messageTimestampMs,
                        isMine = false,
                        deliveryState = DeliveryState.DELIVERED.name,
                        nostrEventId = event.id,
                        groupId = group.gid,
                        contentType = innerType,
                        mediaBase64 = innerMedia.data,
                        mediaDurationMs = innerMedia.durationMs,
                        mediaFilename = innerMedia.filename,
                        mediaMimeType = innerMedia.mimeType,
                        mediaCaption = innerMedia.caption,
                        remoteMessageId = logicalId,
                        replyToId = replyToId,
                    )
                )
                afterCircleMessageStored(event, group, logicalId, replyToId)
                messageNotifier.announce(group.gid, isCircle = true)
                sendDeliveryAck(event.pubkey, event.id)
                return
            }
            // Never store the raw envelope of an attachment that decode() rejected (damaged, or of a
            // kind this version does not know) as the message text: say that it cannot be shown.
            val content = if (com.locapeer.messaging.MediaWire.isEnvelope(group.text))
                context.getString(R.string.chat_attachment_unreadable)
            else group.text
            messageDao.insert(
                MessageEntity(
                    id = event.id,
                    peerId = group.gid,
                    senderPublicKeyHex = event.pubkey,
                    content = content,
                    timestamp = messageTimestampMs,
                    isMine = false,
                    deliveryState = DeliveryState.DELIVERED.name,
                    nostrEventId = event.id,
                    groupId = group.gid,
                    remoteMessageId = logicalId,
                    replyToId = replyToId
                )
            )
            afterCircleMessageStored(event, group, logicalId, replyToId)
            messageNotifier.announce(group.gid, isCircle = true)
            sendDeliveryAck(event.pubkey, event.id)
            return
        }

        // Inline media (image / voice): store the Base64 payload on the row so retention/purge/
        // backup handle it unchanged, mirroring the 1:1 text path (blocked rows stored hidden).
        val media = com.locapeer.messaging.MediaWire.decode(plaintext)
        val mediaType = media?.let { mediaContentType(it.kind) }
        if (media != null && mediaType != null) {
            val preview = com.locapeer.messaging.MediaWire.captionPreview(media) ?: mediaPreview(media)
            val mediaMsg = MessageEntity(
                id = event.id,
                peerId = event.pubkey,
                senderPublicKeyHex = event.pubkey,
                content = preview,
                timestamp = messageTimestampMs,
                isMine = false,
                deliveryState = if (isBlocked) DeliveryState.SENT.name else DeliveryState.DELIVERED.name,
                nostrEventId = event.id,
                isBlocked = isBlocked,
                contentType = mediaType,
                mediaBase64 = media.data,
                mediaDurationMs = media.durationMs,
                mediaFilename = media.filename,
                mediaMimeType = media.mimeType,
                mediaCaption = media.caption
            )
            // A blocked contact's message is stored hidden, so it must not pull the
            // conversation back out of the archive either.
            if (!isBlocked && sender.isArchived && mediaMsg.timestamp > sender.archivedAt) {
                peerDao.unarchive(event.pubkey)
            }
            messageDao.insert(mediaMsg)
            linkWaitingReplies(groupId = null, storedId = event.id)
            applyEarlyEvents(groupId = null, targetId = event.id)
            if (!isBlocked) {
                messageNotifier.announce(event.pubkey, isCircle = false)
                sendDeliveryAck(event.pubkey, event.id)
            }
            return
        }

        val msg = MessageEntity(
            id = event.id,
            peerId = event.pubkey,
            senderPublicKeyHex = event.pubkey,
            // An attachment that decode() rejected must never show its raw envelope.
            content = if (com.locapeer.messaging.MediaWire.isEnvelope(plaintext))
                context.getString(R.string.chat_attachment_unreadable)
            else plaintext,
            timestamp = messageTimestampMs,
            isMine = false,
            deliveryState = if (isBlocked) DeliveryState.SENT.name else DeliveryState.DELIVERED.name,
            nostrEventId = event.id,
            isBlocked = isBlocked
        )
        // Auto-unarchive on receive, but don't let a late-arriving/queued message that predates
        // an explicit archive action silently undo it. A blocked contact's message is stored
        // hidden, so it must not unarchive the conversation either. Only archived rows are
        // written: an unconditional update invalidated every peers-table query (map, contacts,
        // conversation lists) on each incoming message.
        if (!isBlocked && sender.isArchived && msg.timestamp > sender.archivedAt) {
            peerDao.unarchive(event.pubkey)
        }
        messageDao.insert(msg)
        linkWaitingReplies(groupId = null, storedId = event.id)
        applyEarlyEvents(groupId = null, targetId = event.id)
        if (!isBlocked) {
            messageNotifier.announce(event.pubkey, isCircle = false)
            sendDeliveryAck(event.pubkey, event.id)
        }
    }

    /**
     * NIP-09 deletion: remove each referenced message, but only one the signer sent us. The
     * signature was verified by the relay client, and the sender match means nobody can delete
     * messages they didn't write.
     */
    suspend fun processDeletionEvent(event: NostrEvent) {
        // Only contacts can have sent us anything to delete. This check also stops a stranger
        // from stalling the ordered event pipeline with a deletion that lists thousands of ids.
        peerDao.getPeer(event.pubkey) ?: return
        val targetEventIds = event.tags.asSequence()
            .filter { it.firstOrNull() == "e" }
            .mapNotNull { it.getOrNull(1) }
            .distinct()
            .take(MAX_DELETION_TARGETS)
            .toList()
        var deleted = false
        var deletedCircleRow = false
        targetEventIds.forEach { eventId ->
            val msg = messageDao.getByNostrEventId(eventId)
            if (msg != null && msg.senderPublicKeyHex == event.pubkey) {
                messageDao.delete(msg)
                deleted = true
                messageNotifier.refresh(msg.peerId)
                if (msg.groupId != null) deletedCircleRow = true
            } else if (msg == null && eventId.length == 64) {
                // Not here (yet): remember it in case the message is still on its way. Keyed
                // by the signer, so this can only ever suppress the signer's own messages.
                if (earlyDeletions.size >= MAX_EARLY_DELETIONS) {
                    earlyDeletions.iterator().let { val _ = it.next(); it.remove() }
                }
                earlyDeletions.add(earlyDeletionKey(event.pubkey, eventId))
            }
        }
        // Circle rows carry per-member reactions that would otherwise linger as orphans.
        if (deletedCircleRow) messageReactionDao.deleteOrphans()
        if (deleted) com.locapeer.messaging.MediaCache.forgetDeletedMedia(context)
    }

    private fun earlyDeletionKey(senderPubkey: String, eventId: String) = "$senderPubkey:$eventId"

    suspend fun processReadReceiptInBackground(event: NostrEvent) {
        val sender = peerDao.getPeer(event.pubkey) ?: return
        // Like their reactions, a contact's receipts don't show up while messaging is off for them.
        // Delivery acks still count: they are about our own message reaching a device.
        if (!sender.messagingEnabled) return
        val receipt = try { json.decodeFromString<ReadReceiptPayload>(event.content) } catch (e: Exception) { return }
        // Bounded: each id is a database update, and the list is contact-controlled.
        receipt.eventIds.asSequence().distinct().take(ReadReceiptPayload.MAX_IDS).forEach { eventId ->
            messageDao.markReadForPeer(eventId, event.pubkey)
            circleReceiptDao.markRead(eventId, event.pubkey)
        }
    }

    suspend fun processDeliveryAckInBackground(event: NostrEvent) {
        peerDao.getPeer(event.pubkey) ?: return
        val payload = try { json.decodeFromString<DeliveryAckPayload>(event.content) } catch (e: Exception) { return }
        messageDao.markDeliveredForPeer(payload.eventId, event.pubkey)
        circleReceiptDao.markDelivered(payload.eventId, event.pubkey)
    }

    /**
     * Emoji reaction (kind 1070). Only a known contact may react, a circle reaction only applies
     * while the sender is still a member of that circle, and the target row must belong to the
     * thread the payload claims. An empty emoji clears the reaction. One that arrives before its
     * target waits for it, and one older than the reaction already shown is ignored.
     */
    suspend fun processReaction(event: NostrEvent) {
        val sender = peerDao.getPeer(event.pubkey) ?: return
        // A contact with messaging turned off has their messages hidden and their circle
        // messages dropped; their reactions must not show up either.
        if (!sender.messagingEnabled) return
        val payload = try {
            json.decodeFromString<ReactionPayload>(event.content)
        } catch (e: Exception) { return }
        if (payload.emoji.length > ReactionPayload.MAX_EMOJI_CHARS) return
        if (payload.targetId.isBlank() || payload.targetId.length > MAX_MESSAGE_ID_CHARS) return
        val groupId = payload.groupId
        // The author's millisecond time orders reactions made within one second; older
        // releases omit it and fall back to the signed event time. Clamped to now, so a fast
        // clock can't block the reactions that follow.
        val orderedAt = minOf(reactionOrderingTime(event.createdAt, payload.reactedAt), System.currentTimeMillis())
            .coerceAtLeast(0L)
        val target = findTarget(payload.targetId, groupId, event.pubkey)
        if (target == null) {
            earlyEvents.hold(event, groupId, payload.targetId, orderedAt)
            return
        }
        // A circle reaction counts only while its sender is a member.
        if (groupId != null && !circleDao.getMemberPubkeys(groupId).contains(event.pubkey)) return
        if (!messageReactionDao.rememberIfNewest(target.id, event.pubkey, orderedAt)) return
        if (groupId == null) {
            messageDao.setPeerReaction(target.id, payload.emoji.ifBlank { null })
            if (target.isMine && payload.emoji != target.peerReaction.orEmpty()) {
                messageNotifier.announceReaction(target, event.pubkey, payload.emoji)
            }
        } else {
            // Circle: one row per member, so every reactor keeps their own emoji.
            val previous = messageReactionDao.getEmoji(target.id, event.pubkey).orEmpty()
            if (payload.emoji.isBlank()) {
                messageReactionDao.delete(target.id, event.pubkey)
            } else {
                messageReactionDao.upsert(
                    com.locapeer.data.entity.MessageReactionEntity(
                        messageId = target.id,
                        reactorPubkey = event.pubkey,
                        emoji = payload.emoji,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
            if (target.isMine && payload.emoji != previous) {
                messageNotifier.announceReaction(target, event.pubkey, payload.emoji)
            }
        }
    }

    /**
     * Kind 1073: a contact edited one of their own text messages. The target is addressed like a
     * reaction's, and only a text row that the signer sent can change, so nobody can rewrite a
     * message they didn't write. An edit that arrives before its message waits for it.
     */
    suspend fun processMessageEdit(event: NostrEvent) {
        val sender = peerDao.getPeer(event.pubkey) ?: return
        // A contact with messaging off can't change what their earlier messages say, in a 1:1
        // chat or a circle, just as their new messages and reactions are dropped.
        if (!sender.messagingEnabled) return
        val payload = try {
            json.decodeFromString<MessageEditPayload>(event.content)
        } catch (e: Exception) { return }
        if (!isAcceptableEdit(payload.targetId, payload.text, MAX_DM_PLAINTEXT_CHARS)) return
        val groupId = payload.groupId
        // The newest edit wins. The author's millisecond time orders edits made within one
        // second; it is only trusted near the signed event time, and clamped like a message's
        // timestamp so a fast clock can't freeze the text against later edits.
        val editedAt = minOf(editOrderingTime(event.createdAt, payload.editedAt), System.currentTimeMillis())
        val target = findTarget(payload.targetId, groupId, event.pubkey)
        if (target == null) {
            earlyEvents.hold(event, groupId, payload.targetId, editedAt)
            return
        }
        // Circle edits come only from current members, like circle reactions.
        if (groupId != null && !circleDao.getMemberPubkeys(groupId).contains(event.pubkey)) return
        if (!isEditableBySigner(target, event.pubkey)) return
        messageDao.applyEdit(target.id, payload.text, editedAt)
        messageNotifier.refresh(target.peerId)
    }

    /**
     * The message an edit or reaction from [senderPubkey] is about. The 1:1 lookup is scoped to the
     * sender's own thread, so a circle row whose sender-chosen logical id happens to equal
     * [targetId] can never shadow it.
     */
    private suspend fun findTarget(targetId: String, groupId: String?, senderPubkey: String): MessageEntity? =
        if (groupId == null) messageDao.findDirectReactionTarget(targetId, senderPubkey)
        else messageDao.findCircleReactionTarget(targetId, groupId)

    /** Applies the edits and reactions that arrived before the message [targetId] was stored. */
    private suspend fun applyEarlyEvents(groupId: String?, targetId: String) {
        // Edits first, so a reaction is never shown on text that is about to change.
        earlyEvents.take(groupId, targetId).sortedByDescending { it.kind }.forEach {
            if (it.kind == NostrEventKind.MESSAGE_EDIT) processMessageEdit(it) else processReaction(it)
        }
    }

    /** Kind 1074: links a contact's 1:1 reply to the message it quotes. */
    suspend fun processMessageReply(event: NostrEvent) {
        // Also linked while messaging is off for them: the hidden reply shows up, with its quote,
        // once messaging is turned on again.
        peerDao.getPeer(event.pubkey) ?: return
        val payload = try {
            json.decodeFromString<MessageReplyPayload>(event.content)
        } catch (e: Exception) { return }
        if (!isEventIdHex(payload.messageId) || !isEventIdHex(payload.targetId)) return
        linkOrHold(ReplyLink(event.pubkey, groupId = null, replyId = payload.messageId, targetId = payload.targetId))
    }

    /** Applies what was waiting for a circle message, and lets its own quote wait if it has to. */
    private suspend fun afterCircleMessageStored(
        event: NostrEvent,
        group: com.locapeer.messaging.GroupMessage,
        logicalId: String?,
        replyToId: String?,
    ) {
        if (replyToId == null && group.rto.isNotBlank() && group.rto.length <= MAX_MESSAGE_ID_CHARS) {
            waitingReplies.hold(ReplyLink(event.pubkey, group.gid, replyId = event.id, targetId = group.rto))
        }
        if (logicalId == null) return
        linkWaitingReplies(group.gid, logicalId)
        applyEarlyEvents(group.gid, logicalId)
    }

    /** Links the replies that waited for the message [storedId], as the reply itself or its quote. */
    private suspend fun linkWaitingReplies(groupId: String?, storedId: String) =
        waitingReplies.take(groupId, storedId).forEach { linkOrHold(it) }

    /**
     * Shows a reply's quote once both messages are here, and until then keeps the link: relays send
     * stored events newest first, so a reply normally comes before the message it quotes. Only the
     * signer's own reply can be linked, and only to a message in the same thread.
     */
    private suspend fun linkOrHold(link: ReplyLink) {
        val reply = messageDao.getByNostrEventId(link.replyId)
        val target = findTarget(link.targetId, link.groupId, link.signer)
        if (reply == null || target == null) {
            waitingReplies.hold(link)
            return
        }
        // A 1:1 row's thread is its sender, so for those the two checks are one.
        if (reply.isMine || reply.senderPublicKeyHex != link.signer || reply.groupId != link.groupId) return
        if (reply.replyToId != null || target.id == reply.id) return
        messageDao.setReplyTo(reply.id, target.id)
    }

    /**
     * Answers a message that arrived again. The app can stop between storing it and acknowledging
     * it, and the sender would then never see it delivered. Only an unread one needs this: reading
     * it sent a receipt of its own.
     */
    private suspend fun resendDeliveryAck(event: NostrEvent) {
        if (!messageDao.isUnreadFrom(event.id, event.pubkey)) return
        if (peerDao.getPeer(event.pubkey)?.messagingEnabled != true) return
        sendDeliveryAck(event.pubkey, event.id)
    }

    private suspend fun sendDeliveryAck(toPubkey: String, deliveredEventId: String) {
        val (_, pubHex) = keyManager.ensureKeypair()
        val payload = json.encodeToString(DeliveryAckPayload(deliveredEventId))
        val event = NostrEvent.rumor(
            pubKeyHex = pubHex,
            kind = NostrEventKind.DELIVERY_ACK,
            content = payload,
            tags = listOf(listOf("p", toPubkey)),
            crypto = crypto
        )
        relayClient.publishEvent(event)
    }
}

package com.locapeer.messaging

import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.CircleReceiptDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.CircleReceiptEntity
import com.locapeer.data.entity.DeliveryState
import com.locapeer.data.entity.MessageEntity
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val TAG = "MessageSender"

/** Sends text messages and read receipts, for the chat screens and for replies typed into a
 *  notification, where no screen exists. */
@Singleton
class MessageSender @Inject constructor(
    private val messageDao: MessageDao,
    private val peerDao: PeerDao,
    private val circleDao: CircleDao,
    private val circleReceiptDao: CircleReceiptDao,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Sends a 1:1 text message. Call it from a job that runs to the end. */
    internal suspend fun deliverMessage(
        peerId: String,
        content: String,
        replyTo: MessageEntity?,
        onResult: (TextSendResult) -> Unit
    ) {
        var result = TextSendResult.Failed
        try {
            result = if (!fitsInlineTextMessage(content)) TextSendResult.TooLarge
            else sendToPeer(peerId, content, replyTo) { it.copy(content = content) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "sendMessage failed", e)
        } finally {
            onResult(result)
        }
    }

    /**
     * Sends [text], a plain message or a media envelope, to a contact and stores it as one row.
     * [fill] adds the content to that row.
     */
    internal suspend fun sendToPeer(
        peerId: String,
        text: String,
        replyTo: MessageEntity?,
        fill: (MessageEntity) -> MessageEntity
    ): TextSendResult {
        val peer = peerDao.getPeer(peerId) ?: return TextSendResult.Failed
        val (_, pubHex) = keyManager.ensureKeypair()
        // Only a message of this conversation that the contact also holds can be quoted.
        val quoted = replyTo?.takeIf {
            it.groupId == null && it.peerId == peerId && it.nostrEventId.isNotBlank()
        }
        val event = withContext(Dispatchers.Default) {
            NostrEvent.chatMessage(pubHex, peer.publicKeyHex, text, crypto)
        }
        // Store the row BEFORE publishing: a relay's OK can arrive within milliseconds,
        // and if it lands before the insert the SENDING -> SENT update matches nothing
        // and the message shows "sending" forever.
        messageDao.insert(
            fill(
                MessageEntity(
                    id = event.id,
                    peerId = peerId,
                    senderPublicKeyHex = pubHex,
                    content = "",
                    timestamp = System.currentTimeMillis(),
                    isMine = true,
                    deliveryState = DeliveryState.SENDING.name,
                    nostrEventId = event.id,
                    replyToId = quoted?.id
                )
            )
        )
        // Auto-unarchive peer on send
        peerDao.unarchive(peerId)
        relayClient.publishEvent(event)
        // The reply went out as ordinary text, which older versions show as is; the link
        // to the quoted message follows as its own event for versions that understand it.
        if (quoted != null) sendReplyLink(peer.publicKeyHex, event.id, quoted.nostrEventId, pubHex)
        return TextSendResult.Sent
    }

    /** Sends [content] to a circle, for callers already in a job that runs to the end. */
    internal suspend fun deliverGroupMessage(
        circleId: String,
        content: String,
        replyTo: MessageEntity?,
        onResult: (TextSendResult) -> Unit
    ) {
        var result = TextSendResult.Failed
        try {
            result = if (!fitsInlineTextMessage(content)) TextSendResult.TooLarge
            else sendToCircle(circleId, content, replyTo) { it.copy(content = content) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "deliverGroupMessage failed", e)
        } finally {
            onResult(result)
        }
    }

    /**
     * Sends [text], a plain message or a media envelope, to every member of a circle, each in an
     * event of their own, and stores it as one row. [fill] adds the content to that row.
     */
    internal suspend fun sendToCircle(
        circleId: String,
        text: String,
        replyTo: MessageEntity?,
        fill: (MessageEntity) -> MessageEntity
    ): TextSendResult {
        // Every recipient stores the same logical id, which is what a later reaction targets.
        val messageId = UUID.randomUUID().toString()
        // Only a message of this circle can be quoted.
        val quoted = replyTo?.takeIf { it.groupId == circleId }
        val copies = when (val built = buildCircleCopies(circleId, messageId, text, quoted, only = null)) {
            is CircleCopies.Ready -> built
            is CircleCopies.No -> return built.reason
        }
        // Stored BEFORE publishing: a relay's answer can arrive within milliseconds and must find
        // the rows it updates.
        circleReceiptDao.insertMessageWithCopies(
            fill(
                MessageEntity(
                    id = messageId,
                    peerId = circleId,
                    senderPublicKeyHex = copies.senderPubkey,
                    content = "",
                    timestamp = System.currentTimeMillis(),
                    isMine = true,
                    // A circle with no other member has nobody to wait for.
                    deliveryState = (if (copies.events.isEmpty()) DeliveryState.SENT else DeliveryState.SENDING).name,
                    groupId = circleId,
                    nostrEventIdsByMember = copies.idsByMember(),
                    replyToId = quoted?.id,
                )
            ),
            copies.receipts(messageId)
        )
        copies.events.forEach { (_, event) -> relayClient.publishEvent(event) }
        // Posting into an archived circle brings it back, as sending does for a 1:1 chat.
        circleDao.unarchive(circleId)
        return TextSendResult.Sent
    }

    /** Sends a circle message again to the members whose copy failed and who are still in the
     *  circle. The others already have it. [text] is as in [sendToCircle]. */
    internal suspend fun retryCircleMessage(msg: MessageEntity, text: String, replyTo: MessageEntity?) {
        val circleId = msg.groupId ?: return
        val failed = circleReceiptDao.getForMessage(msg.id).filter { it.state == DeliveryState.FAILED.name }
        if (failed.isEmpty()) return
        val copies = buildCircleCopies(circleId, msg.id, text, replyTo, only = failed.map { it.memberPubkey }.toSet())
        // Nobody left to send to: it stays failed.
        if (copies !is CircleCopies.Ready || copies.events.isEmpty()) return
        // The new ids are needed to delete the message for everyone later.
        messageDao.setEventIdsByMember(
            msg.id, listOf(msg.nostrEventIdsByMember, copies.idsByMember()).filter { it.isNotEmpty() }.joinToString(",")
        )
        circleReceiptDao.replaceFailed(msg.id, copies.receipts(msg.id))
        copies.events.forEach { (_, event) -> relayClient.publishEvent(event) }
    }

    private sealed interface CircleCopies {
        class No(val reason: TextSendResult) : CircleCopies

        class Ready(val senderPubkey: String, val events: List<Pair<String, NostrEvent>>) : CircleCopies {
            fun receipts(messageId: String) =
                events.map { (member, event) -> CircleReceiptEntity(event.id, messageId, member) }

            // Both halves are 64 hex characters, so the separators can't occur in them. Read when
            // the message is deleted for everyone: each member needs a deletion of their own event.
            fun idsByMember() = events.joinToString(",") { (member, event) -> "$member:${event.id}" }
        }
    }

    /** One event per member, or only for those in [only]. The envelope names every member, so
     *  recipients can repair their copy of the circle after its membership changed. */
    private suspend fun buildCircleCopies(
        circleId: String,
        messageId: String,
        text: String,
        quoted: MessageEntity?,
        only: Set<String>?
    ): CircleCopies {
        val circle = circleDao.getCircle(circleId) ?: return CircleCopies.No(TextSendResult.Failed)
        val members = circleDao.getMemberPubkeys(circleId).map { it.lowercase() }.distinct()
        val (privHex, pubHex) = keyManager.ensureKeypair()
        val envelope = GroupWire.encode(
            GroupMessage(
                gid = circleId,
                gname = circle.name,
                members = (members + pubHex).distinct(),
                text = text,
                creator = circle.creatorPubkey.lowercase(),
                mid = messageId,
                // Members address the quoted message by its logical id; a message from an older
                // client has none, so the reply then goes out without the link.
                rto = quoted?.let { wireMessageId(it) }.orEmpty()
            ).signed(pubHex, crypto.hexToBytes(privHex))
        )
        if (!fitsInlineTextMessage(envelope)) return CircleCopies.No(TextSendResult.TooLarge)
        val recipients = members.filter { !it.equals(pubHex, ignoreCase = true) && (only == null || it in only) }
        val events = withContext(Dispatchers.Default) {
            recipients.map { member ->
                member to NostrEvent.chatMessage(pubHex, member, envelope, crypto)
            }
        }
        return CircleCopies.Ready(pubHex, events)
    }

    /**
     * Attach the creator-signed circle state ([GroupControl]) to an outgoing group message.
     * As creator, re-sign with a newer version whenever the name or membership changed since the
     * last signature. As a member, forward the creator's latest signature, but only while it still
     * matches what this device holds; otherwise send unsigned rather than a signature that fails.
     */
    private suspend fun GroupMessage.signed(myPubHex: String, myPriv: ByteArray): GroupMessage {
        val circle = checkNotNull(circleDao.matchingSendState(gid, gname, creator, members, myPubHex)) {
            "Circle changed while preparing the message"
        }
        if (circle.creatorPubkey.isBlank()) return this
        val matches = circle.controlSig.isNotEmpty() && GroupControl.verify(
            crypto, circle.controlSig, gid, creator, circle.controlVersion, members, gname
        )
        if (matches) return copy(cver = circle.controlVersion, csig = circle.controlSig)
        if (creator != myPubHex) return this
        // Milliseconds keep versions increasing across reinstalls; +1 covers a clock set back.
        val version = maxOf(circle.controlVersion + 1, System.currentTimeMillis())
        val sig = GroupControl.sign(crypto, myPriv, gid, myPubHex, version, members, gname)
        if (circleDao.setLocalControl(gid, circle.controlVersion, version, sig) == 1) {
            return copy(cver = version, csig = sig)
        }
        // Only reuse a concurrent send's signature for exactly the same snapshot.
        // A leave, edit or deletion must stop both text and media before fan-out.
        val current = checkNotNull(circleDao.matchingSendState(gid, gname, creator, members, myPubHex)) {
            "Circle changed while signing the message"
        }
        check(GroupControl.verify(
            crypto, current.controlSig, gid, creator, current.controlVersion, members, gname
        )) { "No matching signed circle state" }
        return copy(cver = current.controlVersion, csig = current.controlSig)
    }

    /** Publish the [NostrEventKind.MESSAGE_REPLY] link for a 1:1 reply. Best effort: without it
     *  the contact still gets the reply, just without the quote. */
    private suspend fun sendReplyLink(
        recipientPub: String,
        replyEventId: String,
        targetEventId: String,
        pubHex: String
    ) {
        try {
            val payload = json.encodeToString(MessageReplyPayload(replyEventId, targetEventId))
            val event = withContext(Dispatchers.Default) {
                NostrEvent.rumor(
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.MESSAGE_REPLY,
                    content = payload,
                    tags = listOf(listOf("p", recipientPub)),
                    crypto = crypto
                )
            }
            relayClient.publishEvent(event)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "reply link send failed", e)
        }
    }

    private val markReadMutex = Mutex()

    /** Marks a circle read and tells each message's sender, unless read receipts are off. */
    internal suspend fun markGroupRead(circleId: String) {
        val unread = markReadMutex.withLock {
            messageDao.getUnreadInGroup(circleId).also { messageDao.markAllReadForGroup(circleId) }
        }
        if (unread.isEmpty() || !prefs.settings.first().readReceiptsEnabled) return
        unread.filter { it.nostrEventId.isNotEmpty() }.groupBy { it.senderPublicKeyHex }
            .forEach { (sender, messages) -> sendReadReceipt(sender, messages.map { it.nostrEventId }) }
    }

    /** Marks a 1:1 chat read and tells the sender, for messages the user has actually seen,
     *  unless the user turned read receipts off. */
    internal suspend fun markRead(peerId: String) {
        // Serialized: the chat screen marks read on open and on each arrival, and two overlapping
        // read-then-mark passes would send the same read receipts twice.
        val unread = markReadMutex.withLock {
            messageDao.getUnreadEventIds(peerId).also { messageDao.markAllReadForPeer(peerId) }
        }
        if (unread.isNotEmpty() && prefs.settings.first().readReceiptsEnabled) {
            sendReadReceipt(peerId, unread.filter { it.isNotEmpty() })
        }
    }

    private suspend fun sendReadReceipt(peerPubkey: String, eventIds: List<String>) {
        if (eventIds.isEmpty()) return
        try {
            val peer = peerDao.getPeer(peerPubkey) ?: return
            val (_, pubHex) = keyManager.ensureKeypair()
            // Receivers bound how many ids one receipt may carry, so a large backlog is split.
            eventIds.chunked(ReadReceiptPayload.SEND_CHUNK).forEach { chunk ->
                val payload = json.encodeToString(ReadReceiptPayload(chunk))
                val event = withContext(Dispatchers.Default) {
                    NostrEvent.rumor(
                        pubKeyHex = pubHex,
                        kind = NostrEventKind.READ_RECEIPT,
                        content = payload,
                        tags = listOf(listOf("p", peer.publicKeyHex)),
                        crypto = crypto
                    )
                }
                relayClient.publishEvent(event)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sendReadReceipt failed", e)
        }
    }
}

/** This row with the content of a photo, voice note or file; [preview] is its line in the chat list. */
internal fun MessageEntity.withMedia(media: MediaMessage, contentType: String, preview: String) = copy(
    content = preview,
    contentType = contentType,
    mediaBase64 = media.data,
    mediaDurationMs = media.durationMs,
    mediaFilename = media.filename,
    mediaMimeType = media.mimeType,
    mediaCaption = media.caption
)

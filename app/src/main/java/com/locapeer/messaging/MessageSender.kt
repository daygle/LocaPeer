package com.locapeer.messaging

import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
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
            if (!fitsInlineTextMessage(content)) {
                result = TextSendResult.TooLarge
                return
            }
            val peer = peerDao.getPeer(peerId) ?: return
            val (_, pubHex) = keyManager.ensureKeypair()
            // Only a message of this conversation that the contact also holds can be quoted.
            val quoted = replyTo?.takeIf {
                it.groupId == null && it.peerId == peerId && it.nostrEventId.isNotBlank()
            }

            val event = withContext(Dispatchers.Default) {
                val tags = listOf(listOf("p", peer.publicKeyHex))
                NostrEvent.rumor(
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.ENCRYPTED_DM,
                    content = content,
                    tags = tags,
                    crypto = crypto
                )
            }
            // Store the row BEFORE publishing: a relay's OK can arrive within milliseconds,
            // and if it lands before the insert the SENDING -> SENT update matches nothing
            // and the message shows "sending" forever.
            messageDao.insert(
                MessageEntity(
                    id = event.id,
                    peerId = peerId,
                    senderPublicKeyHex = pubHex,
                    content = content,
                    timestamp = System.currentTimeMillis(),
                    isMine = true,
                    deliveryState = DeliveryState.SENDING.name,
                    nostrEventId = event.id,
                    replyToId = quoted?.id
                )
            )
            // Auto-unarchive peer on send
            peerDao.unarchive(peerId)
            relayClient.publishEvent(event)
            result = TextSendResult.Sent
            // The reply went out as ordinary text, which older versions show as is; the link
            // to the quoted message follows as its own event for versions that understand it.
            if (quoted != null) {
                sendReplyLink(peer.publicKeyHex, event.id, quoted.nostrEventId, pubHex)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "sendMessage failed", e)
        } finally {
            onResult(result)
        }
    }

    /** The work of [sendGroupMessage], for callers already in a job that runs to the end. */
    internal suspend fun deliverGroupMessage(
        circleId: String,
        content: String,
        replyTo: MessageEntity?,
        onResult: (TextSendResult) -> Unit
    ) {
        var result = TextSendResult.Failed
        try {
            if (!fitsInlineTextMessage(content)) {
                result = TextSendResult.TooLarge
                return
            }
            val circle = circleDao.getCircle(circleId) ?: return
            val members = circleDao.getMemberPubkeys(circleId).map { it.lowercase() }.distinct()
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val privBytes = crypto.hexToBytes(privHex)
            val fullMembers = (members + pubHex).distinct()
            // Generated before the envelope so every recipient stores the same logical id,
            // which is what a later reaction targets (see [setReaction]).
            val messageId = UUID.randomUUID().toString()
            // Only a message of this circle can be quoted.
            val quoted = replyTo?.takeIf { it.groupId == circleId }
            val envelope = GroupWire.encode(
                GroupMessage(
                    gid = circleId,
                    gname = circle.name,
                    members = fullMembers,
                    text = content,
                    creator = circle.creatorPubkey.lowercase(),
                    mid = messageId,
                    // Members address the quoted message by its logical id; a message from an
                    // older client has none, so the reply then goes out without the link.
                    rto = quoted?.let { wireMessageId(it) }.orEmpty()
                ).signed(pubHex, privBytes)
            )
            if (!fitsInlineTextMessage(envelope)) {
                result = TextSendResult.TooLarge
                return
            }
            // Capture each successfully built event id keyed by recipient pubkey while the
            // fanout runs. Captured BEFORE publish so a partial network failure doesn't
            // strand an unsent event id in the map - we only record what NostrEvent.build
            // actually produced. Consumed later by [deleteMessageFromRemote] to fan out N
            // separate NIP-09 kind-5 events. CSV format because both halves are strict
            // 64-char lowercase hex so `:`/`,` can never collide with payload bytes.
            val idsByMember = mutableListOf<String>()
            var handedOff = false
            withContext(Dispatchers.Default) {
                members.filter { !it.equals(pubHex, ignoreCase = true) }.forEach { memberPub ->
                    try {
                        val event = NostrEvent.rumor(
                            pubKeyHex = pubHex,
                            kind = NostrEventKind.ENCRYPTED_DM,
                            content = envelope,
                            tags = listOf(listOf("p", memberPub)),
                            crypto = crypto
                        )
                        idsByMember.add("$memberPub:${event.id}")
                        relayClient.publishEvent(event)
                        handedOff = true
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.e(TAG, "group send to $memberPub failed", e)
                    }
                }
            }
            // Keep the draft unless at least one recipient's event was handed to the relay
            // client. Recording an event id alone does not mean publish returned successfully.
            if (members.any { !it.equals(pubHex, ignoreCase = true) } && !handedOff) {
                result = TextSendResult.Failed
                return
            }
            messageDao.insert(
                MessageEntity(
                    id = messageId,
                    peerId = circleId,
                    senderPublicKeyHex = pubHex,
                    content = content,
                    timestamp = System.currentTimeMillis(),
                    isMine = true,
                    deliveryState = DeliveryState.SENT.name,
                    nostrEventId = "",
                    groupId = circleId,
                    nostrEventIdsByMember = idsByMember.joinToString(","),
                    replyToId = quoted?.id,
                )
            )
            result = TextSendResult.Sent
            // Posting into an archived circle brings it back, as sending does for a 1:1 chat.
            circleDao.unarchive(circleId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "sendGroupMessage failed", e)
        } finally {
            onResult(result)
        }
    }

    /**
     * Attach the creator-signed circle state ([GroupControl]) to an outgoing group message.
     * As creator, re-sign with a newer version whenever the name or membership changed since the
     * last signature. As a member, forward the creator's latest signature, but only while it still
     * matches what this device holds; otherwise send unsigned rather than a signature that fails.
     */
    internal suspend fun withControl(message: GroupMessage, myPubHex: String, myPriv: ByteArray): GroupMessage {
        return message.signed(myPubHex, myPriv)
    }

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

    /** Marks a 1:1 chat read and tells the sender, for messages the user has actually seen,
     *  unless the user turned read receipts off. */
    internal suspend fun markRead(peerId: String) {
        // Serialized: the chat screen marks read on open and on each arrival, and two overlapping
        // read-then-mark passes would send the same read receipts twice.
        val unread = markReadMutex.withLock {
            messageDao.getUnreadFromPeer(peerId).also { messageDao.markAllReadForPeer(peerId) }
        }
        if (unread.isNotEmpty() && prefs.settings.first().readReceiptsEnabled) sendReadReceipt(peerId, unread.map { it.nostrEventId }.filter { it.isNotEmpty() })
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

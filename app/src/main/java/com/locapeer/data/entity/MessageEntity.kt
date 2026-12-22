package com.locapeer.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Delivery states for outgoing messages. */
enum class DeliveryState { SENDING, SENT, DELIVERED, READ, FAILED }

@Entity(
    tableName = "messages",
    // nostrEventId is looked up for every delivery ack, read receipt, relay OK and deletion;
    // senderPublicKeyHex by purge requests and contact removal. (peerId, timestamp) serves a
    // conversation's newest-first queries without a sort, and lookups by peerId alone.
    // Both unread counts fix isRead and isMine. Circles then group by groupId. Direct
    // chats fix groupId to NULL and isBlocked to 0, leaving peerId in grouping order.
    indices = [
        Index("peerId", "timestamp"), Index("timestamp"), Index("groupId"), Index("nostrEventId"),
        Index("senderPublicKeyHex"),
        Index("isRead", "isMine", "groupId", "isBlocked", "peerId"),
    ]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    /**
     * Thread key. For a 1:1 conversation this is the other participant's deviceId (pubkey).
     * For a circle/group conversation it is the circle id, and [groupId] is set to the same
     * value to mark the row as a group message.
     */
    val peerId: String,
    val senderPublicKeyHex: String,
    val content: String,
    val timestamp: Long,
    val isMine: Boolean,
    val deliveryState: String = DeliveryState.SENT.name,
    val isRead: Boolean = false,
    val nostrEventId: String = "",
    /**
     * Per-recipient event ids for circle (group) messages. Stored as a CSV string of
     * `memberPubHex:eventIdHex` pairs separated by commas, e.g.
     *   "abcdef0123...:deadbeef...,deadbeef...:cafebabe..."
     * Both halves are exactly 64-char lowercase hex so the `:` and `,` delimiters cannot
     * collide with payload contents. Empty string when the row is a 1:1 message or the
     * fan-out recorded nothing (e.g. only-self circle). Populated at send time by
     * [com.locapeer.messaging.MessagingViewModel.sendGroupMessage] /
     * [com.locapeer.messaging.MessagingViewModel.sendGroupMedia], then read at delete
     * time by [com.locapeer.messaging.MessagingViewModel.deleteMessageFromRemote] to
     * publish N separate NIP-09 kind-5 events (one per recipient).
     *
     * Note: the tracking key is just `memberPub` rather than the `(circleId, memberPub)`
     * composite one might expect, because each circle-message row in `messages` already
     * belongs to exactly one circle via this row's [groupId] column. There is no scenario
     * where the same `memberPub:eventId` pair lives under two different circles, so the
     * outer circle identity is implicit in the parent row and we don't need to repeat it.
     */
    val nostrEventIdsByMember: String = "",
    /** True when stored during a messaging block - hidden from UI until unblocked. */
    val isBlocked: Boolean = false,
    /** Non-null circle id when this message belongs to a group conversation; null for 1:1. */
    val groupId: String? = null,
    /** TEXT (default), IMAGE, AUDIO, or FILE. Drives how the chat bubble renders the row. */
    val contentType: String = MessageType.TEXT,
    /**
     * For IMAGE/AUDIO/FILE rows: Base64 (NO_WRAP) of the size-capped media bytes (JPEG for images,
     * AAC/m4a for audio, the file's raw bytes for FILE). Kept inline in the row so message
     * retention, remote purge and backup all continue to work unchanged. Null for text rows.
     */
    val mediaBase64: String? = null,
    /** For AUDIO rows: recording length in milliseconds, shown on the playback bubble. */
    val mediaDurationMs: Long? = null,
    /** For FILE rows: the original display name (e.g. "notes.pdf"), shown on the bubble and used on open. */
    val mediaFilename: String? = null,
    /** For FILE rows: the MIME type (e.g. "application/pdf"), used to launch the right viewer on open. */
    val mediaMimeType: String? = null,
    /** For IMAGE/FILE rows: the words sent with it, shown under it. [content] holds them too, with
     *  an icon in front, for the places that show one line of text. */
    val mediaCaption: String? = null,
    /**
     * A single emoji the local user attached to this message (e.g. "👍"), or null.
     * Published to the other side as a [com.locapeer.messaging.ReactionPayload]; this column keeps
     * this device's own choice, and in a circle it also lets the long-press sheet show the emoji
     * already picked (the per-member rows live in `message_reactions`).
     */
    val reaction: String? = null,
    /**
     * Emoji reaction the other participant put on a 1:1 message, delivered over the wire as a
     * [com.locapeer.messaging.ReactionPayload]. Circle reactions do not use this column: they are
     * stored per member in `message_reactions` so several people can react at once.
     */
    val peerReaction: String? = null,
    /**
     * Circle rows only: the author's logical message id ([com.locapeer.messaging.GroupMessage.mid])
     * for a message received from another member. Rows the user authored keep their own id, so a
     * reaction can target either side by the same value.
     */
    val remoteMessageId: String? = null,
    /**
     * Local [id] of the message this one quotes as a reply, or null. Set when the user replies, or
     * from the sender's reply link (a [com.locapeer.messaging.MessageReplyPayload] for 1:1, the
     * circle envelope's [com.locapeer.messaging.GroupMessage.rto] for circles). The quoted row
     * may since have been deleted; the bubble then says the original is unavailable.
     */
    val replyToId: String? = null,
    /** When the author last edited this text message (epoch ms), or null if never edited. */
    val editedAt: Long? = null
)

/** Values for [MessageEntity.contentType]. Plain strings (not an enum) to keep the Room column simple. */
object MessageType {
    const val TEXT = "TEXT"
    const val IMAGE = "IMAGE"
    const val AUDIO = "AUDIO"
    const val FILE = "FILE"
}

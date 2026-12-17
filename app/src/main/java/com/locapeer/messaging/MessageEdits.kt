package com.locapeer.messaging

import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.MessageType

/**
 * Rules shared by sending and receiving message edits and reply links. Received payloads are
 * untrusted, so the receiver checks the same bounds the sender keeps to.
 */

/** Longest logical or event id an edit may address: a UUID or a 64-char event id. */
internal const val MAX_MESSAGE_ID_CHARS = 64

private val eventIdPattern = Regex("[0-9a-f]{64}")

/** True when [id] has the shape of a Nostr event id (64 lowercase hex). */
internal fun isEventIdHex(id: String): Boolean = eventIdPattern.matches(id)

/**
 * True when an edit addressing [targetId] with new [text] is well formed: a non-blank id of
 * bounded length, and non-blank text within [maxChars] that is not a media or circle envelope
 * (an edit only ever replaces plain text).
 */
internal fun isAcceptableEdit(targetId: String, text: String, maxChars: Int): Boolean =
    targetId.isNotBlank() && targetId.length <= MAX_MESSAGE_ID_CHARS &&
        text.isNotBlank() && text.length <= maxChars &&
        !MediaWire.isEnvelope(text) && !GroupWire.isEnvelope(text)

/** Only the author's own text message, received from them, may be changed by their edit. */
internal fun isEditableBySigner(target: MessageEntity, signerPubkey: String): Boolean =
    !target.isMine && target.senderPublicKeyHex == signerPubkey &&
        target.contentType == MessageType.TEXT

/**
 * The id the other side uses for [msg]: the Nostr event id of a 1:1 message, or the author's
 * logical id of a circle message (own circle rows keep it as their own id; received ones carry
 * it in [MessageEntity.remoteMessageId], null for clients that predate it). Null or blank when
 * the other side has no id to match, e.g. a circle message from an older client.
 */
internal fun wireMessageId(msg: MessageEntity): String? =
    if (msg.groupId != null) msg.remoteMessageId ?: msg.id.takeIf { msg.isMine }
    else msg.nostrEventId

/** Whether the user may edit [msg]: their own plain text message (a shared location pin is not
 *  editable text) that the other side can address. */
internal fun canEditMessage(msg: MessageEntity, isLocationPin: Boolean): Boolean =
    msg.isMine && msg.contentType == MessageType.TEXT && !isLocationPin &&
        !wireMessageId(msg).isNullOrBlank()

/**
 * The time an edit is ordered by, in epoch ms. Nostr event times are whole seconds, so two quick
 * edits would tie; the author's [payloadEditedAt] breaks the tie when it lies within a second of
 * the signed [eventCreatedAtSec] (either side, as the two are read separately), otherwise the
 * event time alone is used.
 */
internal fun editOrderingTime(eventCreatedAtSec: Long, payloadEditedAt: Long): Long {
    val signedMs = eventCreatedAtSec * 1000L
    return if (payloadEditedAt in (signedMs - 1000L)..(signedMs + 999L)) payloadEditedAt else signedMs
}
